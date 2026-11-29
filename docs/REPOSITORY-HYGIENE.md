# Media repository hygiene and naming

**Scope:** This guide records repository hygiene rules and cleanup history. It does not report current PDP status; use the [PDP source index](../.product-experience/README.md) and its source-pinned status records.

## Current cleanup execution and preservation gates (2026-11-29)

Reviewed remote source `b94403f26256a77d54b074982619678a08cc70c5`. This section is the current operational cleanup plan; older dated paragraphs below are historical, not a current ownership or active feature census. The current per-surface configuration has 56 canonical surfaces, 11 supporting units, 469 capability leaves and 30 journeys; do not rename stable IDs. The runtime ownership record remains pre-cutover. No protected file has been deleted or approved for immediate deletion by this review.

### Classification and work order

| Candidate area | Concrete action and deletion gate |
| --- | --- |
| `archive/media-desktop-apps/{ai-voice-desktop,desktop}` and archived endpoint docs | Map runtime/package/docs/fixture/license references; determine whether any supported desktop capability still uses this tree. Transfer needed history through verified immutable custody, migrate any active consumer, retire only exact unreferenced paths. Do not resurrect the removed Python mock. |
| `docs/implementation/` dated work packages, candidate pre/postimages, observations, obsolete master prompts; `.ghatana/` generated records | Separate normative source, active generator inputs, evidence pins and superseded derived output. Archive pinned records via the existing preservation process, remove redundant unpinned generated snapshots only after reproducibility and reference verification. Keep a compact historical index, not duplicated active instructions. |
| `scripts/` older `plan-media-pdp0-*`, `prepare-media-pdp0-*`, `apply-media-pdp0-*`, dated generators | Trace package scripts, imports, subprocess calls, fixtures, docs, CI and reproducibility requirements. Keep current generators/checkers and move superseded one-off scripts only with their required historical inputs. Never delete based on name or age. |
| Root `src/`, `services/document-intelligence/`, `adapters/outbox/`, `adapters/ledger/`, `libs/common/`, `libs/java/common/`, both integration-test trees | Inventory Gradle/TS/Cargo/package roots, reflection/DI/service loading, generated calls and cross-repo installed consumers. Consolidate duplicate behavior under existing canonical owners, migrate imports first, retain contract tests, remove obsolete implementations only after zero live use. DI copy is not an active writer; retain owning source/pins until exact disposition, no Media generic OCR. |
| `deploy/`, `infra/`, `monitoring/`, `docker/`, root endpoint/config docs | Identify active install recipes and safe candidate manifests; retire conflicting old entrypoints and duplicate config only after installed-host/negative deployment guard tests. Keep fail-closed candidates until replaced; no production activation. |
| Legacy public `audio-video` coordinates and upload schema | Do not mass rename or remove published APIs. Migrate real consumers with installed-package and wire golden tests; preserve distinct historical upload metadata readback up to 1 TiB and 2 GiB new/resume contract. Preserve migration lineage and stable PDP IDs. |
| Local build/log/cache/generated output | Remove only documented reproducible outputs in an explicit allowlist after dry-run, with dirty files and active process/cache leases excluded. Keep dependency lockfiles, fixtures, licenses, and intentional generated contract artifacts. Never broad `git clean -fdx`, history rewrite, or blanket archive deletion. |

### Safe cleanup procedure

1. Pin a source revision, run `pnpm audit:repository-hygiene` and `node scripts/audit-media-repository.mjs --json`; classify each candidate as active, compatibility, reproducible, retained history, or proven dead. Extend the existing audit for build graphs, dynamic imports, service loaders, external installed consumers, migration/version pins and generated inputs where missing. Use `git ls-files`, `git grep`, Gradle/pnpm/Cargo graph and reference checks; do not equate basename zero matches or duplicate bytes with nonuse.
2. Use existing [historical-content-preservation.json](development/historical-content-preservation.json) as protected inventory: 42 artifacts / 428652561 bytes (approximately 409 MiB), all held. Reconcile current tree to pinned blob/SHA-256/bytes; inventory the archived desktop and additional historical candidates separately, never silently add or drop protected identities. Review privacy/retention, authorized custodians and encryption/access policy before export to any external destination.
3. Prepare a verified staging directory outside the working tree using existing `node scripts/prepare-media-historical-export.mjs export --destination <new-empty-dir>`; run `node scripts/prepare-media-historical-export.mjs verify-copy --destination <dir>`. Stage alone is not independent immutable custody. Use an owner-approved authenticated immutable store with retention and object versions; publish each object plus trusted manifest, record locator/version/digest/bytes/retention, restore to a separate fresh directory via independent read credentials, verify the restored set against original pinned manifest (not a manifest supplied solely by the remote store). Require 42/42 matches and all source pins/consumer pointers resolved. Do not upload restricted data without permission or delete until exact per-file authorization is recorded.
4. In a separate small deletion change, recheck branch and candidate identity, migrate links/pins to durable archive pointers where supported, confirm no active runtime/source/generator dependencies. Delete only allowlisted paths with preservation satisfied. Run maintained link/source/PDP structural checks, affected unit and installed consumer tests, and archived restore/readback test. Keep rollback/restoration recipe at the pinned commit. Do not rewrite Git history; deleting current-tree bytes does not necessarily shrink clone history.
5. Continue proven-dead unprotected cleanup in parallel after dependency/consumer tests; no need to wait for external archival to remove genuinely unused, reproducible content. Measure current tracked file count/bytes, broken links, duplicate groups, stale script entrypoints, compatibility references and archive restore matches before/after. Require zero new breakage, no lost normative sources or evidence, no unclassified candidates, and a clear count of reclaimed active-tree bytes. No arbitrary file or code reduction quota.
6. Use `historical-artifact-retirement` for its existing acceptance only; cleanup work under other feature IDs remains attached to those features. Record actual results, including blockers, in existing register/preservation and surface documentation rather than creating duplicate inventories. Rerun unchanged tests only when dependency impact or an independent full-install gate justifies it.

## Repository categories and deletion criteria (historical baseline)

The repository contains canonical authored PDP contracts, a prepared copy of the runtime still canonical in `ghatana/services/media`, supported UI/client packages, migration inventories, preserved verification records, and an archived desktop source tree. Those categories have different deletion rules. Do not count historic work packets or old test logs as active development tasks.

The October 12 cleanup removed the dead AI Voice Python success-mock backend, its obsolete desktop setup/launch scripts, invalid service Docker/Kubernetes entry points, and now-retired monitoring/endpoints. The real React `@ghatana/ai-voice-ui-react` package and historical archived desktop code remain. The former `config/docker-compose.prod.yml` was replaced with a non-deployable marker: it previously referenced missing configuration, mutable tags and insecure default passwords; it was not a qualified production deployment.

## Automated source-wide audit

Run `pnpm audit:repository-hygiene` for a read-only inventory of **every Git-tracked file**. Use `node scripts/audit-media-repository.mjs --json` to obtain path-by-path exact-duplicate groups, historical logs, archive references, compatibility names, broken relative Markdown links and nonportable Docker build recipes. Use `node scripts/audit-media-repository.mjs --check` to fail only for unreadable tracked files, broken local links in maintained entry points, or known stale phase-status claims in those guides.

The audit **does not delete** any file. Identical bytes are not enough to justify deleting a file required by a versioned source reference or a consumer. Four duplicate module-local Dockerfiles using the obsolete `products/audio-video` monorepo layout have been retired. The four canonical `docker/Dockerfile.<service>` candidates now consume only an externally built Gradle `installDist` distribution and share one restrictive root `.dockerignore`; they do not compile code inside the container, bypass tests, or imply standalone artifact availability. Generate each distribution in the approved source-composite build first. Validate its binaries, SBOM, rights and runtime before any release.

## Deployment candidates (fail-closed)

Helm's four service workloads, autoscalers and network policy are disabled by default. Enabling an individual service requires a selected lowercase `sha256` image digest; Helm no longer falls back to an implicit chart version. The retired AI Voice mock has no Helm workload. Current static `infra/kubernetes/*.yaml` service Deployments are deliberately **replicas=0** with unpullable `registry.invalid` image references and no enabled Vision autoscaler, so they cannot accidentally deploy unqualified binaries. These are compatibility/integration examples, not an approved rollout.

The Helm service templates now explicitly inject each server's `*_GRPC_PORT` and `AV_HEALTH_PORT` from their own port values rather than relying on the common HTTP health-server's default `8090`. The port contract is source-driven: STT gRPC/health `50051/8090`, TTS `50052/8091`, Vision `50054/8092`, Multimodal `50055/8093`; health uses the Media `HealthMetricsServer` `/health`, `/ready`, and `/metrics` endpoints. Apply actual immutable image digests, admitted providers, secrets, service account and qualified monitoring only in the separate release process.

## Deterministic build intent

The root Gradle `buildAll` task now delegates to the actual full Media build rather than silently invoking only the root `build` task. `buildMediaJvm` selects Media Java subprojects with real build scripts; the pnpm build scopes itself to Media apps/libs/modules instead of rebuilding linked Shared/Tools/Lifecycle siblings. The Rust workspace remains under its own Cargo build. This is a **source-level build graph correction**; it is not a recorded success of running the full polyglot build.

The historical `docs/migration/compatibility-cutover-observation.json` intentionally preserves five obsolete Docker build-context findings from the October 7 snapshot. Its regression test now checks that these problems have been **removed from current files** rather than demanding that unsafe source content be restored. Repository boundary metadata also distinguishes the already complete Media product-definition authority from the still-external canonical runtime writer.

The dependency inventory explicitly lists the four `installDist` output prerequisites required by the Docker runtime images. Those generated binaries are **not** source-pinned or admitted release artifacts. `.dockerignore` is a tracked, pinned build input and the container audit must not confuse a Dockerfile with an available distribution.

## Document Intelligence compatibility boundary

The source-only Vision `OcrService` and `KernelOcrProviderAdapter` were **retired as an actual Build migration** once the public DI v1 client (`DocumentIntelligenceHttpClient`) and the DI-owned Kernel provider (`DiOcrProvider`, kernel#99, ghatana-kernel `platform-kernel/kernel-product-runtime`) existed. The classes and the `adapters/ocr-compat` module are deleted; `ocr-ownership.yaml` records the retirement dispositions. No Media-owned generic OCR engine may be reintroduced — scene text flows through Document Intelligence only.

## Retired root deployments and monitoring

The separate `deploy/k8s/deployment.yaml` had a production-enabled, two-replica Media runtime using a mutable `ghatana/media:0.1.0` reference. It now defaults to **replicas=0**, `MEDIA_RUNTIME_ENABLED=false`, an unpullable `registry.invalid` image and a nonproduction environment. The static PDB permits zero available replicas. Historical source identity and route declarations remain recoverable, but no executable Media writer may be started from this unadmitted prepared-copy repository.

The root `monitoring/docker-compose.monitoring.yml` was similarly retired to `services: {}`: it previously referred to missing local configuration mounts and used default Grafana/PostgreSQL credentials. Canonical metrics/alerts/dashboard source candidates are preserved independently; an installed qualified observability stack needs an explicit deployment owner and configuration.

## Isolated static Kubernetes manifests

Every service, ConfigMap, ServiceAccount, NetworkPolicy, and Namespace in `infra/kubernetes/`, and the separate root runtime candidate in `deploy/k8s/deployment.yaml`, now uses **`media-candidate-not-admitted`**. This is a non-production, non-admitted namespace distinct from the real `media` and `audio-video` namespaces. Even if someone applies the static candidate directory, Services and broad network policies cannot override resources within either active namespace. Service Deployments stay at zero replicas and use unpullable image references. The dedicated namespace itself is not a release approval or safe substitute for validating a final production manifest.

Only `infra/kubernetes/namespace.yaml` declares the candidate `Namespace` resource. The root runtime example references the existing candidate namespace instead of creating a second Namespace definition, avoiding conflicting labels and resource ownership.

## Intent-based naming and preservation

Use Media for new product and domain names; use precise action/outcome names for operations and modules. Preserve published `audio-video` library/package/Gradle and route identities until a tested compatibility migration is admitted. Do not rename the stable 462 capability, 47 screen, or 30 journey identities. Source ownership remains one-way: Shared, Document Intelligence, AI Inference, Platform and Lifecycle generic modules are consumed through public contracts, not copied.

Keep dated verification, immutable source/crosswalk references, source-owned history and `archive/media-desktop-apps` while they have real consumers. Retire a candidate only after identifying its live imports, tests, generator outputs, migration references and release consumers, with no alias drift. Historic reports belong in explicit history and should not be linked as current implementation instructions.

## Limits of this review

A full Git tree census and targeted current-source inspections support the cleanup; the remote GitHub connection does not execute local pnpm, Gradle, cargo, container, or Python suites. Full build verification and regeneration of any affected generated source-index projections must occur against an actual checked-out source cut before claiming the implementation clean/qualified. No post-cleanup full-suite success or production release admission is asserted here.
