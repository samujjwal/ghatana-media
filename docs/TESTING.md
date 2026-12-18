# Media testing

**Native G06 execution.** Run the [Wave 2 vision checks](implementation/MEDIA-WAVE2-ACTIVE-EXECUTION.md) in separate JVMs on a trusted Docker host. The stub exercises isolation, OOM and PID limits. The real worker uses verified FFmpeg binaries and native libraries. Neither run establishes model rights or VIS-03 acceptance.

For Linux AMD64 use the following commands. The Docker Desktop ARM64 equivalents use `linux-arm64`, `linux/arm64` and the provisioner's printed ARM64 package directory.

```bash
bash scripts/prepare-wave2-codecs.sh linux-amd64
export MEDIA_LINUX_CODECS_DIR=/tmp/ghatana-media-codecs/v8.1.2-27-x86_64-unknown-linux-gnu
GHATANA_MEDIA_VISION_WORKER_PLATFORM=linux/amd64 bash scripts/qualification/run-wave2-vision-oci-checks.sh stub
bash scripts/qualification/run-wave2-vision-oci-checks.sh real "$MEDIA_LINUX_CODECS_DIR"
```

On AMD64 the read-only output volume keeper starts with 64 file descriptors so runc can configure its masked paths. PID 1 lowers both limits to 16 before executing sleep. The supervisor refuses to start the codec without the kernel limit readback. The codec worker's limits are unchanged.


**Media-only implementation decision (2026-10-24):** Run all new Media runtime/contract/provider/security/messaging tests from this repository's standalone Gradle build. Legacy `ghatana/services/media` source and tests are read-only comparison inputs; they do not prove current Media implementation. Do not run both runtimes/migration runners against one database or outbox. Local source composites may consume separate platform public APIs. All legacy-only tests must be reconciled into Media under M01–M06 before claiming full backend readiness.

> This guide describes test practices and does not report current PDP status or product meaning. Consult the [PDP source index](../.product-experience/README.md) for phase-owned definitions and live source-pinned status. No Media application has been released.

## Closure Build consumer and native execution boundary

`scripts/generate-media-closure-build.mjs` projects the existing physical topology, Build surfaces, semantic cases and test manifest from canonical Media sources. After changing those inputs, run:

```bash
pnpm generate:closure-build
pnpm check:closure-build
GHATANA_TOOLS_ROOT="$PWD/../ghatana-tools" pnpm test:closure-build
```

The generated projection has 13 physical surfaces, seven compositions, 20 active logical surfaces, 40 Build surfaces, 23 direct obligations and five semantic cases. It reconciles all 56 register surfaces and 30 journeys without copying child denominators or making a parent a prerequisite of its child. These are source-structure observations, not composition receipts or Lifecycle acceptance.

### Direct SDK observation and frozen-workspace recovery

The selected `@audio-video/client` operation suite was executed directly with the lockfile-pinned Vitest 4.1.11 and Zod 4.6.5: **143 tests passed and 12 were explicitly skipped**. The skips are not passes. Earlier resolution of Vitest 5.0.1 was not the pinned test route and is not a product failure.

The filtered frozen install had a sibling-workspace importer mismatch and the package-local dependency links were absent. Do not disable frozen mode or rewrite the shared lockfile merely to link a test dependency. When those exact locked versions already exist in a verified private cache, the scoped recovery is a temporary package-local symlink, removed immediately after the selector. From the Media root in the isolated Plan C layout:

```bash
runtime="$PLAN_ROOT/tmp/media-selected-test-runtime/node_modules"
node -e "const assert=require('node:assert/strict');assert.equal(require('$runtime/vitest/package.json').version,'4.1.11');assert.equal(require('$runtime/zod/package.json').version,'4.6.5')"
test ! -e libs/audio-video-client/node_modules/vitest
test ! -e libs/audio-video-types/node_modules/zod
ln -s "$runtime/vitest" libs/audio-video-client/node_modules/vitest
ln -s "$runtime/zod" libs/audio-video-types/node_modules/zod
cleanup() {
  rm -f libs/audio-video-client/node_modules/vitest libs/audio-video-types/node_modules/zod
}
trap cleanup EXIT
node "$runtime/vitest/vitest.mjs" run \
  --root libs/audio-video-client src/operations.test.ts
```

If either exact package is absent, classify the selector `RUNTIME_UNAVAILABLE`; do not install another version or persist the override. The direct result verifies the SDK source only and does not admit evidence into Lifecycle.

At Lifecycle `ad29929c4ef868b747304b0ada7621cbe984a12e`, the corresponding native manifest-row route is:

```bash
node ../ghatana-lifecycle/tools/gtool/bin/gtool.mjs test \
  --surface media.physical.libs-audio-video-client \
  --manifest-row MEDIA-SDK-CANONICAL-OPERATIONS-001 \
  --explain --json
```

It currently returns `TEST_BINDING_UNAVAILABLE`: Vitest-file execution is restricted to fixed Evidence Contracts files and command-binding configuration inside Lifecycle. CLI and SDK return the same diagnostic before execution. Do not move Media files into Lifecycle-owned paths or disguise Vitest as Node; the platform gap belongs to the Lifecycle owner.

Installed-artifact admission is separately blocked by `CONTRACT_SET_MANIFEST_MEMBER_INVALID`, `CONTRACT_SET_DISTRIBUTION_AUTHORITY_REQUIRED` (AP-02), and `TRACKED_SOURCE_SNAPSHOT_AUTHORITY_REQUIRED` (AP-03). Native currentness also returned `SURFACE_MATERIAL_AUTHORITY_MISSING`, with zero native executions and zero Lifecycle writes. These authority boundaries are not test failures and must not be bypassed with local source status.

### Java artifact prerequisite and product/Explorer scope

`DEV_ARTIFACT_ONLY` is structurally `READY`, but its exact pinned Maven artifacts were absent from the isolated `artifacts/` repository. Java TTS execution therefore remains unavailable until the declared bytes and SHA-256 pins are materialized under `ghatana.media.devMavenRepository`. Do not fall back to `DEV_SOURCE_COMPOSITE` for an artifact-only observation or claim a Java modality result from TypeScript tests. Missing provider credentials, licensed inputs and runtime images similarly block only their real provider/deployment effects.

Explorer scenarios and source projections are not production host behavior. Production browser, recorder, consent, rights, provider and deployment journeys require their own admitted runtime and real acceptance inputs; fixture or negative-only checks cannot close a positive production journey.

### Unchanged baseline observations

The following pre-existing drift remains explicit rather than being normalized by this adoption:

- `test:projection-parity` reports `PDP-3 HTTP identities must be unique`, with 35 actual identities versus 38 expected.
- Typed composition checks pass 39 of 41 tests; two parity tests fail because the live finding census is 42 rather than 38.
- `check:lifecycle-source-inputs` stops on 14 anonymous records under `ownerDefinedOperationContracts.records`; the isolated source-generator tests still pass 9 of 9 and Lifecycle input-preflight tests pass 9 of 9.
- `check:physical-topology` and its deterministic source-backed test report 11 active build manifests without a topology candidate/disposition; the other 14 physical-topology tests pass.
- `check:journey-selectors` passes all 30 journeys, 30 runnable journeys and 79 selectors. Its test suite passes 32 of 33 tests: the remaining stale J-11 expectation omits the real added `MediaStudioJ11TrackedRegionLiveIT.studioEditsAppliesRejectsWrongSourceAndRestoresAfterRestart` selector.
- Build work-package generation remains blocked by the 23 unresolved PDP-2 paths. Its regression suite passes four tests and explicitly skips one for owner reconciliation; this is not a successful generation observation.
- Existing findings retain anonymous requirement-operation identities, stale roster/bridge joins, and the execution census discrepancy of 3,188 versus 3,186.
- The two already-recorded register inconsistencies and every canonical task state remain unchanged. `docs/development/remaining-work.json` still contains 103 tasks: 72 `VERIFIED`, 30 `OPEN`, and one `OPTIONAL_DEFERRED_NO_CORE_BLOCKER`.

Direct source checks, native Gtool diagnostics, admitted evidence, owner acceptance, protected closure, production qualification and release remain separate outcomes.

## Candidate decision/source currentness

Before a model, engine, editor, recorder, generator, animation or simulation candidate is selected/changed, inspect the [consolidated Media decision record](implementation/MEDIA-CANDIDATE-DECISIONS-CONSOLIDATED-2026-10-28.md) and preserve the original PDP-0 choice, the research-only alternative, the exact R9 reference asset and any supersession reason as separate statuses. The source index covers all 22 Media capability families and records source SHA/lineage without admitting binaries, rights or workloads.

```bash
pnpm check:candidate-decision-crosswalk
pnpm test:candidate-decision-crosswalk
```

These checks intentionally fail on changed source selections or lost researched candidates; reconcile the source first, then refresh the read-only index under owner review. They do not execute or approve any model.

## R10 real-model and native host qualification

The [current R10 execution directive](implementation/MEDIA-WAVE2-R10-OWNER-UNBLOCKED-EXECUTION.md) fixes real-model quality/worker-isolation acceptance without changing original task status. Run changed JDK27 selectors on the Mac and Linux ARM64, then affected full suites:

```bash
./gradlew -Pghatana.media.dependencyProfile=DEV_SOURCE_COMPOSITE \
 -Pghatana.media.compositeScope=FOCUSED -Pghatana.media.focusedModules=stt \
 :services:media:libs:java:common:test \
 --tests 'com.ghatana.media.stt.engine.onnx.WhisperOnnxThreadPolicyTest' \
 --tests 'com.ghatana.media.stt.engine.onnx.WhisperDecoderPolicyTest' \
 --no-daemon --max-workers=2 --console=plain

# Real-model integration requires a private rights-cleared source WAV and
# independently authored FULL transcript in GHATANA_MEDIA_WHISPER_GOLD_TRANSCRIPT.
# A keyword match or the model's own output chosen as "gold" is not accepted.
# WHISPER_PERF_QUALIFICATION=RUN enables 1/16/64 model load; the optional
# GHATANA_MEDIA_WHISPER_ORT_INTRA_OP_THREADS={1,2,4} selects an A/B candidate.
```

Linux Vision native **functional** tests from the existing platform matrix do not prove hard native worker isolation. The previous direct cgroup+bubblewrap backend fails closed when delegated v2 cgroups are unavailable inside Docker Desktop. R10 approves a **trusted host-owned per-request OCI supervisor**, preserving no network, bounded image/source mounts and effective CPU/RAM/PID/tmpfs/wall enforcement without supplying Docker socket to the untrusted worker. OOM/fork/time adversarial checks plus actual runtime integration are mandatory before VIS-03 promotion.

## Next five-surface backend conformance (implementation Wave 2)

See [the five-modality/observability execution plan](implementation/MEDIA-BACKEND-MODALITY-WAVE2-EXECUTION.md) for exact STT/TTS/Vision/Multimodal/observability module test commands, 43 RPCs, 99 PDP-0 capability memberships and 12 real/fault/quality scenarios. For source-only plan parity, run `pnpm test:backend-modality-wave2-plan`. Gradle in-process module tests and deterministic negative assertions run independently of the external Docker Compose images.

**GH-90000 is an operational integration-test residual:** previously reported nine compose-stack tests skipped with explicit reason until pinned STT/TTS images are built/published or `AUDIO_VIDEO_STT_IMAGE` and `AUDIO_VIDEO_TTS_IMAGE` are supplied. The image-gated assertions are NOT VERIFIED by green in-process tests; re-run when images and Docker/test provider admission are available. Warn-level Checkstyle is tracked separately; formal gtool/PDP native closure, live deployed writer cutover and Shared convention `VerifyIntentionalPublicApiTask` NO-SOURCE bug are not part of Wave 2 package completion.

**R7 image/Compose correction (October 27):** The STT, TTS, Vision and
Multimodal candidate Dockerfiles now use a Java 27 JRE to match the current
Media bytecode; their hygiene test reads the target from the canonical
Gradle version catalog. The STT/TTS Docker Compose test maps health listeners
to **8090/8091** (not 8080); Testcontainers' HTTP wait owns the health check
without requiring `curl` inside the JRE image. The fixed candidate images
have **not** been built or run on this source cut. They are still not real
provider-eligible images; STT and TTS must fail closed on missing model/voice
admission. The nine Compose skips continue to mean unverified, not accepted.
For negative image bootstrap or positive admitted-provider testing, build the
existing `:installDist` tasks using the appropriate FOCUSED graph, then
use the existing `docker/Dockerfile.*` and explicit image tags. Test image
construction/startup separately from provider effect/quality qualification.

## R9 — model/reference asset integrity and rights evidence

The [R9 consolidated acquisition plan](implementation/MEDIA-WAVE2-R9-EVIDENCE-ACQUISITION-AND-QUALIFICATION.md)
is the implementation handoff for the six external-owner tasks and all
rights/model/corpus/performance prerequisites of the 36 unfinished Wave 2 rows.
The [source catalog](../config/qualification/wave2-reference-candidates.v1.json)
lists exact upstream models and rights limitations without admission claims.
The [evidence crosswalk](../config/qualification/wave2-evidence-to-task-map.v1.json)
covers all 36 open task IDs and leaves the original R8 acceptance authority intact.

```bash
pnpm test:wave2-evidence-intake
pnpm test:wave2-reference-staging
pnpm check:wave2-reference-sources

# Optional model byte staging, explicitly enabled by the operator, off-repo:
node scripts/qualification/prepare-wave2-reference-assets.mjs \
  --candidate stt-whisper-tiny-multilingual \
  --private-destination "$MEDIA_QUALIFICATION_HOME/assets" \
  --acknowledge-review-only
```

These checks verify **only local source metadata and cryptographic/file integrity**.
The tests use synthetic keys and test file bytes; no actual licenses or subject
consent are generated. A verified model file does not make a provider ready.
Real voice/biometric and recording rights require separately authenticated,
purpose/version-scoped and revocable private records; only Shared policy and
Media source/consent authority can admit a dispatch. The checked-in trusted
reviewer list is intentionally empty until genuine independent reviewers
register their keys. A private signed packet that passes this tool still
requires independent legal/runtime/quality decisions. Neither no-key
negative tests nor candidate-source checks close a Wave 2 task.

### Whisper checkpoint/export byte provenance

The metadata-only declaration check reads no model artifact:

```bash
node scripts/qualification/check-whisper-onnx-export-manifest.mjs \
  --manifest "$WHISPER_EXPORT_MANIFEST"
```

When an exact checkpoint/export route has been independently rights-reviewed
and the files already exist locally, opt into bounded byte hashing:

```bash
node scripts/qualification/check-whisper-onnx-export-manifest.mjs \
  --verify-artifacts \
  --manifest "$WHISPER_EXPORT_MANIFEST" \
  --checkpoint-file "$WHISPER_CHECKPOINT_FILE" \
  --artifact-root "$WHISPER_EXPORT_ROOT"
```

This mode does not download, deserialize, convert, or run a model. It hashes
the checkpoint against the pinned candidate digest (capped by the candidate's
100,000,000-byte maximum) and the four declared encoder/decoder files (1 GiB
combined read cap), using bounded streaming reads. The checkpoint parent,
artifact root, and run directories must belong to the current user and must not
be group/world writable. Symlinks and special files are rejected; the tool
assumes cooperative same-user inputs and does not claim race-proof isolation.
The path-free JSON output carries the verified digests/sizes and declared
converter/environment/export/frontend pins. It proves byte matches only;
rights, export license, reproducibility, model parity, reference quality,
host qualification, and inference admission remain independent.

## Remaining backend physical surfaces — additive Wave 3 source check

**Updated pushed-source test direction (October 30, 2026; corpus selection amended November 3):** The 18 formerly missing commit prefixes are reachable at `main@f70e9b04`. Do not repeat source implementation. The [terminal source/qualification plan](implementation/MEDIA-BACKEND-TERMINAL-QUALIFICATION-2026-10-30.md) and `pnpm test:backend-terminal-qualification` guard every original R8 task and the 17 new owner qualification work packages. The source-controlled qualification readback reports host OCI stub 4/4, broker 3/3, real FFmpeg 3/3, PNG 4/4, local Alertmanager fire/resolve, and GH-90000 nine Compose **development-image** tests PASS. AS-07/VS-07 in-process string-byte microbenchmarks do not qualify real transport or c1/c16/c64. Required WebRTC/adaptive HTTP/HLS/DASH/lease renew, lawful English/Nepali ASR gold through the active Common Voice alternative or approved app-domain data, genuine licensed models/voice, Ghatana #252/#254 API installed consumers, real quality+capacity, 32 disabled AEP tests and H-08 live product-host film still need actual owner/result evidence. FLEURS is deferred and nonblocking; its historical results and original R8/R10 statuses are unchanged. Hindi is deferred. Wave 2 original 22/30/6 remains unchanged; no PDP/gtool release/production claim. See the [current corpus disposition](implementation/MEDIA-ASR-CORPUS-DISPOSITION-2026-11-03.md).


The [combined backend implementation plan](implementation/MEDIA-BACKEND-REMAINING-SURFACES-2026-10-30.md) includes exact **36 unfinished Wave 2 original R8 IDs** (30 PARTIAL + 6 OWNER_EXTERNAL; 22 previously verified preserved), **88 Wave 3 tasks across 15 remaining backend/support physical surfaces**, and **8 headless production outcome tasks**. The [read-only PDP/task coverage index](implementation/MEDIA-BACKEND-REMAINDER-SOURCE-COVERAGE.v1.json) retains source R8/R10 identity, owner, gates, prerequisites and 26 cross-wave links, while 29 physical candidates, 21 logical consumers and 602 remaining PDP capability memberships are accounted for. Run `pnpm test:backend-remaining-surfaces-plan` for its **eleven source/plan checks**. These checks validate recorded task parity/acyclicity, **not implementation readiness or a current host/model/rights proof**. Only the original active Wave 2 §10 and R8 acceptance owner may promote a Wave 2 task.

For real code use targeted `./gradlew :services:media:modules:audio-streaming:test`, `...:modules:video-streaming:test`, `...:modules:infrastructure:persistence:test`, `...:modules:infrastructure:cache:test`, `...:adapters:ledger:test`, `...:adapters:data-cloud-media:test`, `...:adapters:agent-tools-media:test`, and relevant Media common/integration test selectors only after checking current `settings.gradle.kts`. Rust/TypeScript packages must be tested under their own Cargo/pnpm workspace ownership. Do not rerun Wave 2 provider/model qualification for unchanged inputs.

For the selected 15-group Wave 3 cohort, run:

    pnpm run test:selected-backend-suite

The fixed cohort is `JC`, `MC`, `TY`, `RS`, `IP`, `CA`, `LD`, `AS`, `VS`,
`DC`, `OC`, `AT`, `SK`, `CT`, and `IT`, in the order recorded by
`scripts/qualification/run-selected-backend-suite.mjs`. `OC` is represented
only by the OCR retirement and consumer-inventory guards; the retired
`adapters/ocr-compat` module is never restored. Gradle commands run serially
and offline with fresh tasks; Rust uses Cargo offline. TypeScript commands run
the declared package scripts without installing dependencies. The runner
continues after a target failure and reports only static commands and test
counts. A skipped test produces `PARTIAL`, missing test counts or unavailable
tools/dependencies produce `UNAVAILABLE`, and neither is a pass. A full
`PASS` across the local cohort is Track A test evidence; it does not by itself
complete IT-06's mixed-workload/resource acceptance, qualify real providers or
models, or close any Wave 2, PDP, Lifecycle, deployment, or release gate.

The nine GH-90000 image-dependent compose tests remain explicitly skipped until pinned service images exist; a skip is not a pass. Warn-only Checkstyle, Shared NO-SOURCE public-API verifier bug, gtool/PDP Track B, private-provider rights and legacy operational cutover are separate from nonblocking Media engineering. Do not start a second production DB, queue worker or outbox publisher while old runtime may still be active.

## Scope and intent

The active Media test surface covers runtime contracts, artifact upload and
durability, job lifecycle and recovery, streams and backpressure, consent and
privacy, provider governance/fallback, HTTP security/routes, and the durable
S3/PostgreSQL adapters. Local closure is intentionally split by dependency:
fast tests use in-memory fakes; durable tests use H2 or Testcontainers; the
full integration surface requires Docker. None of these focused commands
requires real customer media or a remote provider.

There is no active aggregate `service-contract.yaml`. Contract validation uses
the source-specific authorities: OpenAPI plus the route manifest for HTTP,
protobuf descriptors for gRPC, provider manifest entries for provider
availability, and the canonical PDP-1/PDP-3 registries for semantic and
experience parity. Do not recreate an aggregate file as a second source of
truth.

Media tests and structural checkers produce local observations only.
`ghatana-tools` supplies reusable Product Definition/Experience validation and
generic Explorer mechanics; `ghatana-lifecycle` owns cross-repository evidence
admission, currentness, receipts, readiness, and convergence outputs. A passing
Media test or applicability audit does not assign `CLOSED`, `CURRENT`, or
`READY` and does not issue receipts or calculate convergence distance.

## Test layers

| Layer | Intent | External dependencies | Primary locations | Applicability |
| --- | --- | --- | --- | --- |
| Tier 0: runtime contracts | Validate modality/provider identities, disclosure sanitization, privacy sanitizers, and fallback rules | None | runtime-contracts/src/test/java | Every contract or governance change |
| Tier 1: in-memory runtime | Validate MediaRuntime state machines, local stores/providers, consent, jobs, streams, timeout, restart reconciliation, and security | None | launcher/src/test/java | Default local closure and PR feedback |
| Tier 1: feature modules | Validate STT, TTS, vision, multimodal, audio-stream, and video-stream domain behavior | Usually none; module fakes | Corresponding modules/*/src/test | When a modality or stream implementation changes |
| Tier 2: provider/storage adapter | Validate HTTP provider fences/governance and PostgreSQL/S3 store semantics with embedded or containerized dependencies | H2 for some tests; Testcontainers PostgreSQL/LocalStack for integration cases | providers/aws-postgresql/src/test/java | Storage, provider, consent, or migration changes |
| Contract/API | Verify route manifest and OpenAPI consumption | None | modules/integration-tests/src/test/java | Required when routes, schemas, or permissions change |
| Tier 3: full integration | Exercise complete workflows, provider lifecycle, durable stores, and service boundaries | Docker/Testcontainers | integration-tests/src/test | Main/release validation when infrastructure is available |

## Locations, fixtures, and providers

Important runtime-contract tests include
MediaExternalDisclosureSanitizerTest, MediaModalityContractsTest,
MediaPrivacySanitizersTest, and MediaProcessingProviderFallbackContractTest.

Launcher coverage includes MediaRuntimeActiveTest,
MediaRuntimeConfigValidationTest, MediaRuntimeJobGovernanceTest,
MediaRuntimeJobTimeoutTest, MediaRuntimeRestartReconciliationTest,
MediaRuntimeStreamTimeoutTest, MediaConsentRevocationTest,
MediaSemanticRedactionRuntimeTest, MediaSecurityFilterTest, and
MediaHttpTerminalFrameBodyTest. These tests use local stores, deterministic
providers, byte arrays, synthetic identifiers, and provider fakes to keep
failure and recovery deterministic.

The durable provider tests include PostgreSQL/H2 state tests, HTTP processing
and streaming provider tests, external governance, cancellation fences, and
close fences. Testcontainers-backed cases use PostgreSQL and LocalStack for
the S3/object-store behavior. The OpenAPI consumption test is
MediaOpenApiContractConsumptionTest under
modules/integration-tests/src/test/java.

The source has separate speech, vision, multimodal, audio-stream, and
video-stream test suites. They validate feature modules and provider contracts;
they do not by themselves prove that the standalone launcher has a configured
external provider.

## Focused local commands

Run from the repository root:

    pnpm check:development-version-policy
    pnpm test:presentation-architecture
    pnpm check:presentation-architecture
    pnpm test:tools-media-consumer
    pnpm test:shared-media-consumer
    pnpm check:product-experience-local
    pnpm test:product-experience-local
    pnpm test:experience-browser

    ./gradlew :services:media:runtime-contracts:test
    ./gradlew :services:media:launcher:test --tests 'com.ghatana.media.launcher.MediaRuntimeActiveTest'
    ./gradlew :services:media:launcher:test --tests 'com.ghatana.media.launcher.MediaRuntimeRestartReconciliationTest'
    ./gradlew :services:media:launcher:test --tests 'com.ghatana.media.launcher.MediaConsentRevocationTest'
    ./gradlew :services:media:launcher:test --tests 'com.ghatana.media.launcher.MediaRuntimeStreamTimeoutTest'
    ./gradlew :services:media:providers:aws-postgresql:test --tests 'com.ghatana.media.provider.aws.MediaAwsPostgresqlRuntimeStateTest'
    ./gradlew :services:media:providers:aws-postgresql:test --tests 'com.ghatana.media.provider.aws.MediaHttpProvidersTest'
    ./gradlew :services:media:modules:integration-tests:test \
      --tests 'com.ghatana.audio.video.integration.MediaOpenApiContractConsumptionTest'
    ./gradlew :services:media:launcher:check --no-build-cache
    ./gradlew :services:media:providers:aws-postgresql:check --no-build-cache

The full integration target is intentionally separate:

    ./gradlew :services:media:integration-tests:test

It runs integration-tagged workflows and requires Docker/Testcontainers. Use
it when durable infrastructure and external test dependencies are available,
not as the fast local closure command.

### Common Voice v27 English/Nepali pilot

The checked-in profile records only aggregate preparation status. The selected
clip IDs and hashes belong in the separate owner-only metadata root. Focused
metadata and synthetic safety checks are:

    pnpm run check:common-voice-v27-profile
    pnpm run test:common-voice-v27-profile
    pnpm run test:common-voice-pilot-manifest
    pnpm run test:common-voice-reference-review
    pnpm run test:common-voice-retention-cli
    pnpm run test:common-voice-retention-launch-agent

The real manifest preparation command requires the two already-acquired pinned
archives and separate private roots:

    pnpm run prepare:common-voice-v27-pilot-manifest -- \
      --en-archive "$HOME/Downloads/1789502799671-cv-corpus-27.0-2026-09-11-en.tar.gz" \
      --ne-np-archive "$HOME/Downloads/1789491018738-cv-corpus-27.0-2026-09-11-ne-NP.tar.gz" \
      --metadata-root "$HOME/Library/Application Support/Ghatana Media/Common Voice/metadata" \
      --audio-root "$HOME/Library/Application Support/Ghatana Media/Common Voice/audio"

It streams each full archive to validate its pinned test metadata and tar
members, hashes the selected 24 test MP3s per locale without extracting or
decoding them, and records only the aggregate result to stdout. The private
metadata contains local archive hashes, selected clip IDs and audio hashes;
none should be logged or checked in. This is manifest preparation only and
does not admit real inference, establish speaker disjointness, or satisfy
FLEURS-specific or production-quality acceptance.

For a human reference check, run the local-only review tool for
one locale at a time, pointing it at the already prepared private manifest:

```bash
pnpm run review:common-voice-reference-pilot -- \
  --archive "$HOME/Downloads/1789491018738-cv-corpus-27.0-2026-09-11-ne-NP.tar.gz" \
  --locale ne-NP \
  --pilot-manifest "$HOME/Library/Application Support/Ghatana Media/Common Voice/metadata/metadata-<run-id>/pilot-manifest.json" \
  --metadata-root "$HOME/Library/Application Support/Ghatana Media/Common Voice/metadata" \
  --audio-root "$HOME/Library/Application Support/Ghatana Media/Common Voice/audio"
```

The reviewer opens the printed `127.0.0.1` URL, plays each selected clip, and
marks whether its pinned sentence matches. The loader re-streams the exact
archive, verifies its private archive hash and the selected audio hashes, and
parses `test.tsv` in bounded 64 KiB chunks (1 MiB maximum line), retaining only
the selected sentences, and holds selected audio in memory. It does not
extract audio to disk or use a model; browser traffic stays on loopback and
the tool makes no external network request. The page disables caching; on completion, only aggregate
counts bound to the private clip-manifest digest are retained in owner-only
metadata for 90 days. The reviewer must be fluent in the target language; the
tool does not establish reviewer identity, fluency, or independence. Any
mismatch, unintelligible clip, or skip keeps the gold-reference gate open.
Completing this reference check does not admit inference. The English archive
is about 88 GB and must be streamed again for its selected audio, so start with
Nepali if you want to limit the first review pass.

## Wave 2 macOS and Linux platform matrix

The repository runner `scripts/test-media-wave2-platform-matrix.sh` captures
the Media and Shared commit IDs, host and execution OS/architecture, Java
version, selected Docker image/digest and resource caps, native codec digests,
JUnit counts, and each skipped test with its reason. Reports are written as
`$MEDIA_MATRIX_REPORT_DIR/<mode>.json`, with a matching Gradle log and a
run-stamped resource-profile TSV for core lanes (default report directory:
`${TMPDIR:-/tmp}/ghatana-media-wave2-platform-results`). The report describes
test execution only; it does not promote a Wave 2 task or qualify a provider,
model, rights grant, deployment, or release.

When Gradle exits non-zero, the JSON also includes a bounded `gradleFailure`
diagnostic with the concise `What went wrong` summary and failed task paths.
This is separate from JUnit counts: configuration failures before test XML are
reported as Gradle failures with zero reported tests, never as a passing test
result.

Run the primary Apple Silicon lanes with JDK 27 and an adjacent
`ghatana-shared` checkout:

```bash
./scripts/test-media-wave2-platform-matrix.sh mac-core
./scripts/test-media-wave2-platform-matrix.sh mac-integration
GHATANA_MEDIA_FFMPEG=/absolute/pinned/mac/ffmpeg \
GHATANA_MEDIA_FFPROBE=/absolute/pinned/mac/ffprobe \
  ./scripts/test-media-wave2-platform-matrix.sh mac-native
```

The native lane requires the exact macOS SHA-256 pins already recorded in
`VisionNativeBoundedIT`; the test refuses a different binary and fails if any
native test is skipped. Mac RSS is sampled for diagnostics and is not a hard
per-child memory limit. `mac-integration` runs the existing integration,
launcher, and PostgreSQL provider projects. Its JSON lists GH-90000 Compose
skips individually when the required STT/TTS images are unavailable.

Run Linux ARM64 JVM tests in Docker Desktop on the same Mac. The lane archives
clean committed Media and Shared sources into a fresh scratch directory and
applies container memory, CPU, PID, and temporary-storage limits. It refuses
dirty source checkouts because they would not match the archived source cut.
Gradle outputs and the build cache are not shared with the host lane.
The runner keeps a Gradle user cache per Linux architecture under the report
directory to avoid redownloading tooling; every run still gets fresh source and
project build output. The default PID cap is 512 to accommodate the bounded
64-request fixture while keeping the container process count capped; override
it with `MEDIA_MATRIX_PIDS` if needed. The Linux `/tmp` tmpfs permits executable
mappings because OpenCV extracts its pinned JNI library there; this is confined
to the disposable, resource-capped test container. Set
`MEDIA_MATRIX_GRADLE_CACHE` to choose another cache directory.

```bash
MEDIA_MATRIX_IMAGE='eclipse-temurin:27-jdk@sha256:<reviewed-digest>' \
  ./scripts/test-media-wave2-platform-matrix.sh linux-arm64-core
MEDIA_LINUX_CODECS_DIR=/absolute/pinned/linux-arm64-codecs \
MEDIA_MATRIX_IMAGE='eclipse-temurin:27-jdk@sha256:<reviewed-digest>' \
  ./scripts/test-media-wave2-platform-matrix.sh linux-arm64-native
```

### Source-pinned codec setup for the native matrix

The missing external codec executables can now be provisioned without operator
downloads, unpinned PATH lookup or a second runtime implementation. The opt-in
`scripts/prepare-wave2-codecs.sh` fetches the fixed
`serversideup/ffmpeg-lgpl-builds@v8.1.2-27` release archive, verifies its
platform-specific published SHA-256, rejects unsafe tar entries and extracts
only to a private, bounded temporary directory. It retains the exact archive;
`VisionNativeBoundedIT` checks both the archive's fixed digest and that the
actual `ffmpeg` and `ffprobe` executables match archived members. If an exact
release archive is already cached, `GHATANA_MEDIA_CODEC_ARCHIVE_SOURCE` may
point to it; the provisioner copies it into its private scratch directory and
still requires the same pinned SHA-256 before extraction. `PROVISION.json`
records whether the archive came from the network or a local cache. Existing
direct executable SHA-256 profiles remain supported.

```bash
# From the Media root. No sudo, no global binary install, no runtime admission.
bash scripts/prepare-wave2-codecs.sh mac-arm64
bash scripts/prepare-wave2-codecs.sh linux-arm64

# Use this in place of the macOS command above with a fresh output directory.
GHATANA_MEDIA_CODEC_ARCHIVE_SOURCE=/absolute/path/to/ffmpeg-8.1.2-aarch64-apple-darwin.tar.gz \
  bash scripts/prepare-wave2-codecs.sh mac-arm64 /absolute/path/to/fresh-output

# Default output directory is /tmp/ghatana-media-codecs; use the paths
# actually printed by the provisioner, or supply your own isolated output root.
export GHATANA_MEDIA_FFMPEG=/tmp/ghatana-media-codecs/v8.1.2-27-aarch64-apple-darwin/ffmpeg
export GHATANA_MEDIA_FFPROBE=/tmp/ghatana-media-codecs/v8.1.2-27-aarch64-apple-darwin/ffprobe
export GHATANA_MEDIA_CODEC_ARCHIVE=/tmp/ghatana-media-codecs/v8.1.2-27-aarch64-apple-darwin/ffmpeg-8.1.2-aarch64-apple-darwin.tar.gz
./scripts/test-media-wave2-platform-matrix.sh mac-native

export MEDIA_LINUX_CODECS_DIR=/tmp/ghatana-media-codecs/v8.1.2-27-aarch64-unknown-linux-gnu
MEDIA_MATRIX_IMAGE='eclipse-temurin:27-jdk@sha256:<reviewed-image-digest>' \
  ./scripts/test-media-wave2-platform-matrix.sh linux-arm64-native
```

The release's Linux LGPL profile uses `libopenh264` instead of
the older GPL test binary's `libx264`; the test selects that encoder only
when the digest-pinned archive profile is used and checks the actual encoder
before the codec fixture. A missing image2 codec, executable dynamic library,
H.264 encoder, model, or platform capability must report a failing/unsupported
qualification, never a fabricated pass. Its model and patent/license obligations
are still evaluated independently for any future product distribution.

No binary is placed in the repository. A successful native suite is
codec/host test evidence only: it does not prove hard per-child RSS/CPU caps
on macOS, real model inference, provider admission, quality thresholds or
delivery qualification. Linux sandbox cgroup resource ceilings and
unprivileged native runner probes are separate requirements.

The Linux native lane requires FFmpeg/FFprobe files matching the Linux ARM64
pins in `VisionNativeBoundedIT`, mounted read-only. The outer Docker cgroup
limits are hard limits for the test container, not per-child production
sandbox proof. An unpinned image is reported as smoke-only. Optional
`linux-amd64-core` / `linux-amd64-native` lanes check functional compatibility;
emulated timings are never host performance evidence. Windows remains outside
this Wave 2 matrix.

## Product-definition generation order

After changing Product Definition sources, regenerate the manifest and Explorer
index before projecting the three phase candidates. Then regenerate the manifest
and index to capture refreshed candidate source references, run that generation
again to confirm byte-stable output, and perform strict projection checks:

    pnpm generate:product-definition-manifest
    node scripts/generate-media-phase-projections.mjs
    pnpm generate:product-definition-manifest
    pnpm generate:product-definition-manifest
    node scripts/generate-media-phase-projections.mjs --check --strict
    node scripts/generate-media-phase-projections.mjs --check --strict

Each generated candidate carries the current public schema's top-level field
inventory. Generation fails when a schema field lacks a candidate mapping or
disposition, when a required field is omitted, or when an empty collection has
neither a blocker nor an explicit empty-source disposition. The residual audit
independently rereads the public schema and checks that inventory against the
candidate and mapping records. These checks catch top-level omissions; they do
not establish nested semantic completeness, owner acceptance, or Lifecycle
currentness. The regression is covered by
`tests/media-product-definition-residuals.test.mjs`.

The phase candidates are themselves indexed Product Definition files. Their
generated `sourceAuthorities` can add explicit source-path mentions, including
PDP-3 screen-contract paths, so the post-projection manifest pass updates the
provenance-only dependency edges. This is an expected synchronization step; it
does not make those edges semantic dependencies or currentness evidence.

The per-leaf capability implementation inventory is a separate conservative
engineering view. After changing the task register, family map, or capability
catalog, refresh and verify its generated artifact and run its source-bound
tests:

    node scripts/generate-media-capability-implementation-crosswalk.mjs
    pnpm check:capability-implementation-crosswalk
    pnpm test:capability-implementation-crosswalk

`NOT_IMPLEMENTED` remains the default until a task explicitly binds complete
behavior to a capability family; a verified prerequisite does not implement
the leaf. `OPTIONAL_DEFERRED` leaves carry no blocking or verified-task refs.
This inventory does not establish semantic acceptance or lifecycle status.

Historical isolated-build issue (October 8 source cut): an older, broad
source-composite configuration was blocked by the Ghatana service-contract
utility's `libs.jackson.dataformat.yaml` alias. **This no longer describes
the selected Media FOCUSED graph.** The October 26 macOS ARM64 and Linux ARM64
core suites and macOS runtime-integration suite executed on the same pinned
source cut without importing that optional Data Cloud/Event Plane graph.
`compositeScope=FULL` Data Cloud integration is still independently blocked
until the Ghatana-owned Java 21 / Shared Java 27 public consumer boundary is
implemented and tested. See the active owner directive in
`implementation/MEDIA-WAVE2-OWNER-IMPLEMENTATION-DIRECTIVE-2026-10-27.md`.

The browser experience audit starts from a running Explorer preview at
`http://127.0.0.1:4179/` and exercises all 29 synthetic scenarios, the generated
source index, all 47 valid Product proposal routes, the inline
artifact-verification specialization, Verify, keyboard mode/phase navigation,
accessible names, console/page errors, and horizontal overflow at six recorded
viewports. It writes screenshots and a JSON report to
`/tmp/media-experience-browser-audit` by default. This is deterministic browser
evidence and visual-review input; it is not independent human approval,
pixel-reference conformance, or lifecycle-owned acceptance evidence.

The 2026-10-08 rerun against the regenerated 315-record index passed across all
29 scenarios, 47 Product proposal routes, the dedicated `#tools-review` route,
and six viewports, with no assertion, console, or page errors. The Tools Review
assertion verifies the consumer result, local SNAPSHOT label, absent Lifecycle
currentness, and no owner acceptance. The report is stored under
`/tmp/media-experience-browser-audit`.

The Media manifests request Shared and Tools packages at `0.1.0-SNAPSHOT`.
The Media pnpm workspace now resolves these from sibling source packages, and
the workspace install plus the Explorer dependency-closure build and typecheck
pass. The lockfile records those dependencies as local workspace links. This
does not prove public registry resolution or immutable release binding. The
`test:shared-media-consumer` script remains a separate isolated consumer check
that packs local Shared development artifacts, compiles and packs Media UI
against those tarballs, then checks public exports in an isolated TypeScript and
Vite consumer.

The current Media Vite build passes but still reports browser-build warnings for
externalized `fs/promises` and `node:path` imports from Shared's
`AccessibilityAuditorEngine.js`, ignored `use client` directives in the
`lucide-react` dependency tree, Zod annotations, and a chunk above 500 KB. These
remain part of GAP-02.

The `test:tools-media-consumer` harness builds and packs the Tools Product
Development dependency closure in a fresh temporary directory, stages only the
Media experience package and consumer bridge, imports Tools validators, checks
schema exports, projects a synthetic Product Definition through public
Development Traceability, and exercises public exports via `createExplorer`
for load, render, inspect, and dispatch. It also checks that no Lifecycle
currentness is claimed. The Vite Tools Review route runs this same bridge; the
Product and Explore modes remain Media-owned. The harness requires the adjacent
`ghatana-tools` checkout and its installed build dependencies; it does not prove
registry publication, Tools owner acceptance, production host integration, or
Lifecycle currentness/receipts.

`pnpm check:release-version-policy` is intended for release qualification
source/artifact state; it rejects active SNAPSHOT versions and is expected to
fail on the normal development branch.

## Dependency and artifact admission boundary

The checked local profiles are development and consumer-verification profiles,
not release dependency profiles. The Media workspace pins its declared Shared
TypeScript packages to `0.1.0-SNAPSHOT`, Tools Product Development packages to
`0.1.0-SNAPSHOT`, Lifecycle TypeScript packages to `0.1.0-rc.1`, and
`@ghatana/evidence-contracts` to `0.1.0-rc.1`. Workspace substitution resolves
those coordinates from sibling source. Isolated Shared and Tools checks pack
local source artifacts; `test:lifecycle-consumer-artifact` deploys the sibling
Lifecycle Evidence Contracts package and tests it from an isolated consumer.
These checks establish local public-export/consumer behavior for those observed
artifacts, not immutable registry artifacts or upstream owner acceptance.

The reuse decision record still marks release admission and the transitive
SBOM/license review as pending. In particular, the Lifecycle Evidence Contracts
package metadata reports `UNLICENSED`; this is not a legal permission or
prohibition finding, and distribution remains blocked pending owner license
resolution and dependency review. Shared accessibility has a recorded
`axe-core` MPL-2.0 transitive-license caveat. No full distribution SBOM or
independent license decision is established by the local consumer tests.
External codecs, engines, models, model weights, fonts, and media assets remain
unadmitted until their exact version/build and distribution profile pass the
reuse, license, security, isolation, and benchmark gates. A source candidate or
successful local build does not admit it for runtime or distribution.

## Development composite builds

In standalone `compositeScope=FULL`, Gradle includes Media plus available
Shared, Tools, Kernel and selected Ghatana source projects as needed by
optional adapters. For routine Media core, launcher and runtime integration
tests use `compositeScope=FOCUSED` with a named `focusedModules` allowlist;
it includes Shared and excludes optional Tools, Kernel, Data Cloud, Event
Plane, AI Inference and Lifecycle source builds. Both modes preserve canonical
artifact coordinates and use source substitution; a focused core test is not a
substitute for the separate FULL public-consumer compatibility test. The verified versions are Shared
`0.1.0-SNAPSHOT`, Tools Java runtime `0.1.0-rc.1`, Tools Product Development
TypeScript packages `0.1.0-SNAPSHOT`, and Kernel `0.1.0` (stable, without a
SNAPSHOT suffix). The version-policy checker enforces these Gradle coordinates
and the included Shared, Tools, and Lifecycle TypeScript package trains. The
composite is optional when a sibling checkout is absent; in that case Gradle
uses the declared published coordinates. The sibling `ghatana-lifecycle` is
also included as a separate composite and pnpm workspace source; Lifecycle
remains independently owned from Tools. Its root and TypeScript package
versions are `0.1.0-rc.1`; the Evidence Generator embeds
`0.1.0-rc.1` in its package and Gradle artifact coordinates. Its
`tool-product.json` and checked-in resource template carry `0.1.0-SNAPSHOT`
metadata; the Evidence Generator `processResources` rule rewrites the generated
JAR resource identity from the Gradle project version, verified as
`0.1.0-rc.1`. Media currently has no direct Lifecycle dependencies, so this
makes Lifecycle source projects available to local development without adding
a Media product dependency or substituting an artifact that Media does not
consume. Lifecycle's tarball overrides stay in Lifecycle's standalone
workspace configuration; this description does not assert those overrides
apply when Media is the workspace root.

`./gradlew projects` lists the included builds. Use Gradle `dependencyInsight`
for `com.ghatana.platform:core`, `com.ghatana.platform:tool-runtime`, or
`com.ghatana.kernel:kernel-product-api` to confirm source substitution. Media's
pnpm composite workspace includes the Media packages, all Shared TypeScript
packages, and the 11 Tools Product Development packages in the Media app's
dependency closure, plus Lifecycle's `libs/*` and `tools/*` packages. Named
`shared`, `tools`, and `lifecycle` catalogs keep sibling toolchain ranges
isolated, and exact SNAPSHOT dependencies
resolve to local source. From Media, `pnpm install` prepares that graph and
`pnpm --filter @ghatana/media-experience-explorer... run build` or `run typecheck`
builds/checks its dependency closure. The Tools Product Development source set
excludes Lifecycle-owned closure and evidence packages; they resolve from the
separate `ghatana-lifecycle` sibling. Tools and Shared packages outside this
Media consumer closure retain their own workspace setup.

## Failure, recovery, and concurrency coverage

| Behavior | What to exercise | Relevant tests |
| --- | --- | --- |
| Upload integrity | Sequential chunks, bounds, per-chunk/full checksum, finalization claim, dedup, incomplete cleanup | Durable runtime-state tests and launcher upload tests |
| Job idempotency and leases | Same tenant/request, optimistic version, worker lease, stale owner/fence, bounded concurrency | MediaRuntimeActiveTest and provider runtime-state tests |
| Job timeout/fallback | Provider timeout, safe fallback, terminal failure, no blind duplicate after restart | MediaRuntimeJobTimeoutTest, fallback contract, HTTP provider tests |
| Restart recovery | Non-terminal job reconciliation and unknown provider outcome | MediaRuntimeRestartReconciliationTest |
| Cancellation truth | Confirmed, unconfirmed, unsupported cancellation and close fences | Launcher cancellation tests and provider fence tests |
| Consent/privacy | Expiry, revocation, purpose/region/retention/biometric checks, semantic redaction | MediaRuntimeJobGovernanceTest, MediaConsentRevocationTest, MediaSemanticRedactionRuntimeTest, privacy tests |
| Stream safety | Token hash, reconnect lease, sequence acknowledgement, timeout, bounded buffer, close | MediaRuntimeStreamTimeoutTest, terminal-frame and stream module tests |
| Security and transport | Tenant/principal binding, permissions, request bounds, route availability | MediaSecurityFilterTest, OpenAPI consumption test |
| Durable recovery | PostgreSQL migrations, S3 object/chunk state, leases, consent, physical retention/erasure | AWS/PostgreSQL runtime-state and integration tests |

Concurrency tests must demonstrate one durable job for an idempotent request,
one valid worker lease, optimistic conflict handling, bounded active jobs,
ordered stream frames, and no buffer growth beyond the configured bound.

## Suite applicability and honest limits

- Run runtime-contract and launcher in-memory tests for every Media domain or
  policy change.
- Run the provider module tests for HTTP provider, S3/PostgreSQL, migration,
  consent, privacy, or lease changes. Container-backed cases may require Docker
  and network access to the test services.
- Run the OpenAPI consumption test for route/schema/permission changes.
- Run the full integration module only when the required containers and
  provider fixtures are available. Its success is not implied by a local
  diagnostic launcher run.
- Local stores are non-durable and local providers are diagnostic. They do not
  validate real media quality, remote cancellation truth, S3/PostgreSQL
  failover, Event Plane delivery, or production erasure guarantees.

### Isolated persistence PostgreSQL integration

Run the legacy JPA persistence integration tests explicitly when Docker is
available:

```bash
./gradlew :services:media:modules:infrastructure:persistence:integrationTest \
  --no-daemon --max-workers=2
```

This task uses a disposable PostgreSQL Testcontainer and Hibernate-created
schema. It does not verify the canonical applied Flyway history, the live
legacy writer, or production cutover. The regular persistence `test` task
continues to exclude Docker-dependent integration classes.

### Provider migration compatibility (V001–V029)

Run the focused provider migration fixtures with Docker available:

```bash
./gradlew :services:media:providers:aws-postgresql:test \
  --tests com.ghatana.media.provider.aws.MediaMigrationLineageFixtureTest \
  --tests com.ghatana.media.provider.aws.Ip06LegacyMigrationCompatibilityTest \
  --tests com.ghatana.media.provider.aws.Ip06FlywayProcessCrashRecoveryTest \
  --tests com.ghatana.media.provider.aws.MediaLegacyMigrationHistoryReadbackTest \
  --tests com.ghatana.media.provider.aws.MediaLegacyMigrationSnapshotArtifactTest \
  --no-daemon --max-workers=2
```

The provider tests use the checked-in V001–V029 source chain and isolated
fixtures. `MediaMigrationLineageFixtureTest` exercises the V001–V009 fixture
forward to V029 and checks old-column readback and data preservation.
`Ip06LegacyMigrationCompatibilityTest` validates the pinned test-only
V001–V016 historical source fixture, a synthetic V016 snapshot baseline to
V029, and PostgreSQL rollback/retry after an injected V021 failure.
`Ip06FlywayProcessCrashRecoveryTest` kills separate migration JVMs inside
V021 and V029 and verifies transaction rollback, preserved prior history, and
fresh-process resume. `MediaLegacyMigrationHistoryReadbackTest` checks a live
synthetic PostgreSQL applied-history readback against the pinned manifest.
`MediaLegacyMigrationSnapshotArtifactTest` regenerates and byte-checks the
test-only snapshot. An additional test-only PostgreSQL role has its write
grant revoked after the synthetic forward migration to check that SQL itself
denies the role's next update; this does not identify or authenticate the
legacy runtime's real database principal.

The historical V001–V016 fixture is pinned to source commit
`d62557fdaac7a324e036ca25f672d2a62ac532ea`; its synthetic rows and manifest do
not prove the applied history of a deployed database. These tests establish
nonproduction compatibility and PostgreSQL transaction behavior only. They do
not prove authentic legacy-writer denial, production data cutover, or approval
to run two runtimes against one database.
