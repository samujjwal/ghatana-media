# Product-experience decision log

This log records product-authority decisions and governance choices. Proposed
semantics remain proposals; migration preparation and file presence do not
constitute runtime or phase acceptance.

## Accepted decisions

### PXD-001 — Accept the migration boundary slice

- **Status:** accepted, limited to P0-001.
- **Authority:** the user's explicit approval to include the minimal boundary
  slice during migration preparation.
- **Scope:** product identity, ownership, named consumers and compatibility,
  and authority-transfer conditions recorded in
  [`pdp-0-product-truth/PRODUCT-TRUTH.md`](./pdp-0-product-truth/PRODUCT-TRUTH.md)
  and [`BOUNDARY.md`](../BOUNDARY.md).
- **Excludes:** full Product Truth acceptance, source cutover, runtime/data
  handover, production deployment, capability qualification, and readiness.
- **Evidence:** [`acceptance.yaml`](./acceptance.yaml), the migration boundary
  record, and the target boundary document.

### PXD-002 — Keep generic Document Intelligence outside Media

- **Status:** accepted ownership overlay.
- **Authority:** the user's supplemental Document Intelligence instruction,
  recorded in [MDI-001](../docs/migration/decisions/MDI-001-document-intelligence-ownership.md).
- **Decision:** Shared owns `@ghatana/documents` and
  `@ghatana/document-extraction`; Ghatana owns the reusable
  `services/document-intelligence` runtime; Media owns media-specific temporal
  and scene-text semantics and may consume the public service API through a
  narrow adapter.
- **Scope note:** This does not add providers, formats, a new OCR API, or
  runtime activation.

### PXD-003 — Approve the canonical four-phase authority model, with comments

- **Status:** approved for the authority model only; not a PDP phase acceptance.
- **Authority:** the user's explicit 2026-10-06 instruction delegated Media
  product-owner review and approval/comment disposition for the supplied
  hardening plan.
- **Approved:** PDP-0 owns Product Truth; PDP-1 owns canonical domain/data
  meaning; PDP-2 owns design and interface systems; PDP-3 owns complete
  product experiences; the Experience Explorer is a projection outside those
  phases. The migration boundary and Document Intelligence ownership remain
  limited to PXD-001/PXD-002.
- **Comments returned:**
  1. PDP-0 scope is not ready for full acceptance: the current local check
     reports 385 unresolved leaf-level journey references, 445 leaves without
     owner-approved operation-specific bounds, and 123 proposal actions still
     needing capability-reachability review. Resolve only from source/owner
     evidence; do not infer numeric bounds or product commitments. The
     malformed `families` sequence in `capabilities.yaml` and corresponding
     requirement indentation are repaired, and the affected files parse with
     local PyYAML. The repository regression remains text-level because the
     pinned Node parser dependency cannot currently be resolved: pnpm receives
     an unauthenticated registry 404 for private `@ghatana/tokens`. Keep the
     parser-backed CI check open until a supported registry/lockfile path is
     available; local parser success is not portable CI evidence.
  2. PDP-1 operation, state, event, evidence, privacy, versioning, and
     interoperability registries must define Media meaning and explicit
     projection status; observed OpenAPI/protobuf/SDK/runtime shapes are not
     semantic acceptance. The initial PDP1-002 preflight reported 133 of 146
     proposal actions without operation references. At the 2026-10-07 owner-
     decision snapshot, PXD-007's 2026-10-06 exact
     partition was 11 single proposed links, one ambiguous link, and 134
     unresolved actions; its nine logical families did not establish
     complete per-operation contracts. PDP3-002 confirms 27 HTTP operation IDs match the OpenAPI and
     runtime route inventories, while all 15 experience route/action mappings
     remain unresolved and no per-operation HTTP contract records exist. Its
     43 gRPC registry entries match the four active proto files, but all 43
     experience bindings remain pending, no per-operation gRPC contracts
     exist, and proposed MultimodalService names conflict with declared RPC
     names. The registry's stale “26 active” count label has since been
     corrected to match the 43-RPC source census, with a regression preserving
     all 43 pending owner bindings; this arithmetic cleanup does not resolve
     wire authority or semantic mappings. The plan's 11
     fixture CLI commands remain distinct from the 12-entry broader proposal
     registry, which adds an unbound job-retry command. SDK inventory counts
     (an earlier 22-ID scan versus 27 current registry entries, including
     apparent parser false positives) remain unreconciled. Four Agent Tool
     handlers and 15 event names lack complete canonical bindings. Keep each
     identity and count source-scoped; resolve mappings with relevant owners
     rather than inferring parity.
  3. PDP-2 GUI and interface registries are proposals. At the time of this
     decision, `libs/audio-video-ui` declared `@ghatana/tokens`,
     `@ghatana/theme`, and `@ghatana/design-system` at `0.1.2`, while the
     inspected Shared source used `0.1.0-SNAPSHOT`; public-registry requests
     for the then-declared version returned 404. Media's active declarations
     have since been normalized to `0.1.0-SNAPSHOT`. The former version drift
     is historical, not the current blocker: lockfile resolution and isolated
     Media consumer verification remain open for the private development
     artifacts. Explorer consumes none of the named Shared packages. Do not
     copy Shared tokens or create a local substitute.
  4. PDP-3's 47 screen proposals (plus one separately indexed job-family
     specialization) and observed machine interfaces are not complete
     contracts merely because they are indexed. PDP3-001 found all 47 have
     surface/template/layout/pattern proposals and state labels, but only
     41/47 have component refs; none has explicit token, domain-object,
     operation, entry/exit, action-consequence, or screen-verification
     contracts. Only one has fixture refs; responsive refs are unresolved
     placeholders, and state labels are not canonical state refs. Resolve
     actions, operations, states, scenarios, surface bindings, journey steps,
     and verification against the plan, preserving the fixed denominator
     unless authoritative reconciliation changes it.
  5. Superseded for artifact identity and display classification only by
     PXD-024: the authored identity registry preserves committed IDs and pins
     added IDs across relocation. This metadata is not semantic authority.
  6. Keep Tools-native schema binding, Lifecycle-owned currentness and receipts, owner acceptance,
     independent P0-010 review, specialist appointments, publication, and
     qualification explicitly pending. Do not generate local substitutes.
  7. PDP2-002/003 are not complete because registries exist. The GUI pattern
     catalog has 13 entries but lacks dedicated rendering, activity/attention,
     and destructive-lifecycle patterns; review/approval, general recovery,
     and unavailable-capability coverage is only partial. Explorer styles.css
     contains 645 hex-color and 1,713 px occurrences without material
     screen-to-token/component/layout/template provenance, and MediaTaskFlow
     still uses local utility color roles and a local state-tone mapping.
     Preserve the Explorer as a projection, document justified exceptions,
     and defer MediaTaskFlow state changes until PDP1-003 mappings and Shared
     package binding are settled.
  8. The first PDP1-001 proposal review returned bounded provenance comments:
     add a source-family crosswalk for the seven observed-only candidates;
     cite a source or explicit proposal basis for each relationship
     cardinality; label the sample-position context constraint as unaccepted
     proposal; and record a reproducible local parse/reference check. These
     items were addressed and narrowly approved by PXD-005 as proposal
     structure/provenance only; this does not constitute PDP-1 semantic
     acceptance.
  9. Rechecking the revised source references found five nonexistent composite
     fragment IDs in proposed relationship records (`MediaProjectVersion`,
     `MediaProject-and-MediaAsset`, `MediaAsset-and-MediaArtifact`,
     `SceneGraph-and-SimulationWorld`, and `AnimationGraph-and-SceneGraph`).
     Those five references were replaced with exact PDP-0 IDs, and the
     documented local reference check now verifies PDP-0 YAML fragments
     against actual keys and record IDs. The independent rerun passed. PXD-005
     records the bounded disposition; proposal cardinalities were not changed
     to fit storage shapes.
  10. PDP3-004 registries are inventories/proposals, not complete product
      experiences: 11 fixture commands are disconnected from production; the
      12-entry broader CLI proposal overlaps but differs; 15 event names lack
      semantic/delivery contracts; four tool handlers lack the required
      per-tool authority/input/result/finality contracts; and 25 service
      implementation entries lack product-to-product consumer contracts.
      Keep production CLI, event transport guarantees, Agent Tool runtime
      authority, consumer acceptance, and service qualification open.
  11. PDP3-005 has 30 journey files and 130 declared steps, but the 14-item
      per-journey contract is not complete. Eight steps lack a view reference;
      no uniform step-level object/state/operation/authority/decision/transition,
      degraded/recovery, requirement, and verification bindings exist. J-29 and
      J-30 remain four string-named steps each with unresolved owner decisions
      and no fixtures. Preserve the 30-journey and 130-step denominators and do
      not infer behavioral proof from local structural checks or Explorer
      proposals.
  12. At the 2026-10-07 owner-decision snapshot, PDP1-002's 2026-10-06
      decision inventory partitioned 146 actions into 11 single
      proposed mappings, one ambiguous mapping, and 134 unresolved actions;
      it then inventoried 27 HTTP IDs, 43 gRPC identities (24 proposed family links,
      19 unresolved), 11 fixture CLI commands, 12 distinct broader CLI
      proposals, 27 SDK registry IDs, four tool handlers, and 15 event names.
      The HTTP, SDK, tool, and event operation bindings remain unresolved; the
      operation-family proposals do not imply accepted semantics or complete
      per-operation mapping.
- **Excludes:** acceptance of PDP-0 through PDP-3 as complete; any Tools or
  Shared owner decision; runtime qualification; source cutover; release or
  production readiness; and IMP-05 Web/CLI implementation.
- **Evidence:** the supplied hardening plan, the current phase overview pages,
  `acceptance.yaml`, `surface-registry.yaml`, `mandatory-surface-closure-matrix.yaml`,
  and the repeatable local product-definition checker.

### PXD-004 — Approve PDP0-004 scope-status normalization, with comments

- **Status:** approved for scope classification only; not full PDP-0 acceptance.
- **Authority:** the user's explicit 2026-10-06 delegation to review and
  disposition the supplied hardening plan as Media product owner.
- **Approved:** use the plan's seven-value `scopeStatus` vocabulary as the
  product-scope axis, separate from implementation, qualification, runtime
  availability, and license admission. The 38 requirements, 38 capability
  families, 462 capability leaves, and 30 journeys are `TARGET` because they
  are included in the supplied target product scope. Compatibility wording in
  an operation does not by itself make it `COMPATIBILITY_ONLY`; seven such
  keyword-derived assignments were corrected using the plan's §6.2 and §6.9
  scope statements.
- **Comments returned:** source YAML parses locally and all 568 record-level
  labels match the approved vocabulary. The repository still lacks portable
  Node parser-backed CI coverage: pnpm cannot resolve private `@ghatana/tokens`
  from the configured unauthenticated registry. Local PyYAML success is not CI
  proof. The 445 unresolved capability bounds, 385 leaf-level journey
  references, 123 action reachability reviews, and one component-family gap
  remain open; this decision does not settle their semantics.
- **Excludes:** full PDP-0 acceptance or P0-010 independent review; PDP-1
  semantic acceptance; implementation, licensing, qualification, availability,
  publication, external owner decisions, source cutover, or release readiness.
- **Evidence:** `acceptance.yaml` entry
  `ACCEPT-INPUT-HARDENING-PDP0-004`, the supplied hardening plan, local parsed
  registry counts, and `GAP-MEDIA-NODE-YAML-PARSER`.

### PXD-005 — Approve PDP1-001 proposal structure and provenance, with comments

- **Status:** approved for source-reconciled proposal structure only; no
  domain semantics or PDP-1 phase acceptance.
- **Authority:** the user's explicit 2026-10-06 delegation to review and
  disposition the supplied hardening plan as Media product owner.
- **Approved:** the PDP1-001 inventory envelope of 37 proposed/observed-only
  domain-object records, 13 value-object records, and 11 proposed
  relationships; the source-family crosswalk for seven observed-only
  candidates; the per-relationship source/proposal basis and explicit
  non-storage-cardinality caveats; the unaccepted/proposed status of the
  sample-position context; and the exact PDP-0 YAML fragment references
  validated by the documented local structural check. The five invalid
  composite fragments found in owner review were corrected to exact source
  IDs. This accepts only the source-reconciliation and proposal-labeling
  structure, not the named objects, values, cardinalities, or domain rules.
- **Comments returned:** runtime Java, TypeScript, OpenAPI, protobuf, and
  persistence remain observations rather than canonical winners. “Not
  applicable” in a source-family crosswalk is not proof of product-level
  absence. Artifact-version identity, transcript ancestry, time/unit/coordinate
  semantics, event/operation mappings, storage guarantees, and all proposed
  object/relationship semantics remain unresolved pending the relevant Media,
  platform, and consumer owners. PyYAML 6.0.3 verification is workstation-local
  structural evidence, not portable CI parsing or semantic acceptance.
- **Excludes:** semantic acceptance of PDP-1 or PDP-0; state, operation, event,
  privacy, versioning, offline, or interoperability decisions; specialist or
  independent P0-010 review; Tools/Shared or external consumer decisions;
  native receipts/currentness, publication, qualification, cutover, or release
  readiness.
- **Evidence:** `ACCEPT-INPUT-HARDENING-PDP1-001`; `DOMAIN-MODEL.md`,
  `domain-objects.yaml`, `value-objects.yaml`, and `relationships.yaml`; the
  documented PyYAML structural/reference check; `pnpm
  test:product-definition-authority` (7/7); `pnpm
  check:product-definition-authority`; `pnpm check:product-experience-local`;
  and `git diff --check`.

### PXD-006 — Normalize acceptance inputs to canonical PDP phases

- **Status:** approved for acceptance-ledger structure only; no phase decision
  or product-semantic acceptance.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media
  product owner and disposition the supplied four-phase hardening plan.
- **Approved:** phase acceptance inputs must name PDP-0 Product Truth, PDP-1
  Canonical Domain and Data Model, PDP-2 Design Language and Interface System,
  and PDP-3 Complete Product Experience in that order. Preserve the existing
  P0 work-item identifiers; migrate the former P1 design-language record to
  PDP-2 and former P2 experience record to PDP-3 while retaining their old IDs
  only as `legacyId` crosswalk metadata. Add a pending aggregate PDP-1 gate
  whose prerequisite is independent PDP-0/P0-010 acceptance. Move the former
  P3 Explorer record to a separate projection-acceptance collection; Explorer
  is not a PDP phase. Update the acceptance-input schema version and prerequisite
  labels as needed, without changing any human decision status or evidence
  class.
- **Comments returned:** this is a structural migration of the Media-owned
  input ledger only. It does not make any phase accepted, satisfy P0-010, appoint
  specialists, authorize Tools/Shared decisions, generate Lifecycle-owned currentness/receipts,
  publish packages, qualify runtime behavior, or change implementation gates.
  The Tools-owned schema/validator binding remains pending; compatibility is
  preserved locally through explicit legacy-ID metadata and a regression test.
- **Excludes:** all product semantics and phase acceptance; Lifecycle-owned
  admission/currentness/receipts; publication, qualification, source cutover,
  release readiness, and production IMP-05.
- **Evidence:** the plan's canonical phase definitions and Explorer boundary
  (sections 1 and 18); its ordered waves and explicit cleanup invariant to
  eliminate the old phase model from active Product Definition tooling;
  `ACCEPT-INPUT-PDP-1` through `ACCEPT-INPUT-PDP-3`,
  `projectionAcceptanceInputs`, and the focused ledger regression.

### PXD-007 — Approve PDP1-002 operation registry structure, with comments

- **Status:** approved for proposal schema and source-denominator inventory
  only; no operation semantics or PDP-1 phase acceptance.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media
  product owner and review the supplied hardening plan.
- **Approved:** at the 2026-10-06 decision snapshot, `operations.yaml` contained
  nine distinct logical-operation proposals, each with the plan's 22 required
  contract fields. Source inventory
  and proposal mappings are explicitly separated. The current source
  decision-date denominators are recorded without collapsing scopes: 146 UI actions split
  into 11 single proposed links, one ambiguous link, and 134 unresolved; 27
  HTTP operation IDs; 43 service-qualified gRPC RPCs with 24 proposed family
  links and 19 unresolved identities; 11 synthetic fixture CLI commands plus
  a distinct 12-command broader proposal registry; 27 SDK registry IDs; four
  Agent Tool handlers; and 15 observed event names. Duplicate-key-safe local
  YAML and source-set checks passed. This approves the inventory/proposal
  structure, not any operation boundary, field meaning, or mapping.
- **Decision-date comments returned:** 134 UI action links remained unresolved and
  `media.action.request-transcription` remains ambiguous. All 27 HTTP operation
  identities are inventoried but their logical-operation links remain
  unresolved. The 24 gRPC family links are proposals only; 19 RPC identities
  remain unresolved, and none has owner-approved wire semantics. All SDK
  registry IDs remain unbound; `for`, `if`, and `clearTimeout` remain
  unadjudicated inventory candidates, and the legacy client methods are a
  separate surface. The 11 fixture commands are not a production CLI; the
  broader 12-entry registry's extra retry command is still a proposal. Tool
  handler and event identities do not establish admitted contracts, event
  triggers, delivery/order/replay guarantees, or runtime behavior. Operation
  granularity, actors, authority, contexts, preconditions, effects, affected
  objects, transitions, finality, failure/recovery, idempotency, and evidence
  require domain/consumer/platform owner decisions.
- **Excludes:** semantic acceptance of any operation or projection; full
  mapping of all actions/interfaces; PDP-1 phase acceptance; state/event/privacy
  decisions; external API, protobuf, Shared, Tool, event, storage, or consumer
  owner acceptance; runtime qualification, native receipts/currentness,
  publication, cutover, or release readiness.
- **Evidence:** `ACCEPT-INPUT-HARDENING-PDP1-002`; `operations.yaml`; the
  duplicate-key-safe PyYAML 6.0.3 check of all 22 fields and exact source ID
  sets; `test:product-definition-authority` regression; authority/local checks;
  and `git diff --check`.
- **2026-10-08 source-status update:** `operations.yaml` now contains 14 proposal
  records: nine logical-operation families and five source-specific records.
  Fourteen of 146 UI actions have exact proposed operation refs; zero are
  ambiguous and 132 remain unresolved. The 43-RPC inventory has 17 proposed
  family refs and 26 unresolved identities. This refresh changes inventory
  only; it accepts no operation semantics, mapping, runtime reachability, or
  wire behavior.

### PXD-008 — Approve PDP1-003 state/transition extraction structure, with comments

- **Status:** approved for source-exact proposal inventory only; no state
  meanings, guards, mappings, or PDP-1 phase acceptance.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media
  product owner and review the supplied hardening plan.
- **Approved:** `states.yaml` preserves all 11 PDP-0 source machine IDs and
  status dimensions, with 75 exact source state spellings; `transitions.yaml`
  preserves 49 ordered transition relations by source machine/index. The
  rights/consent machine remains empty because the cited source enumerates no
  states or transitions. Runtime/API/UI/TypeScript/protobuf spellings are
  inventoried only as observed projections. Proposal-only authority labels,
  unresolved operation/event/permission/effect bindings, and source guards
  not promoted are retained.
- **Comments returned:** `RETRY_PENDING`/`RETRYING` and
  `CANCEL_REQUESTED`/`CANCELLING` remain distinct unresolved source spellings;
  the observed lossy mapping from `CANCELLING` to `RUNNING` is not accepted.
  `OUTCOME_UNKNOWN`, `RECONCILING`, and `PARTIALLY_SUCCEEDED` remain scoped to
  their source machine/projection until the Media and interface owners decide
  otherwise. No React component, TypeScript type, OpenAPI schema, protobuf,
  Java enum, or runtime adapter gains canonical state authority from this
  inventory. Duplicate-key-safe source reconciliation passed locally; that is
  not portable YAML CI, semantic acceptance, or runtime parity evidence.
- **Excludes:** state meanings, legal transitions, guards, terminality, safe
  actions, presentation mappings, operation/event/permission/effect bindings,
  full PDP-1 or PDP-0 acceptance, specialist/P0-010 review, external owner
  decisions, native receipts/currentness, publication, qualification, or
  release readiness.
- **Evidence:** `ACCEPT-INPUT-HARDENING-PDP1-003`; `states.yaml`,
  `transitions.yaml`, and `DOMAIN-MODEL.md`; duplicate-key-safe source
  comparison of 11 machines, 75 ordered state spellings, and 49 transition
  relations; focused authority/local checks and `git diff --check`.

### PXD-009 — Approve active phase-taxonomy normalization, with comments

- **Status:** approved for active phase-meaning and metadata-label alignment
  only; no PDP semantic acceptance or phase acceptance.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media
  product owner and disposition the supplied four-phase hardening plan.
- **Approved:** active Product Definition labels and owned metadata fields use
  the canonical map: former P0 Product Truth becomes PDP-0; former P1 Design
  Language becomes PDP-2; former P2 Product Experience becomes PDP-3; and
  former P3 Explorer is identified as a projection outside the PDP phases.
  In-repository field references were migrated with focused regressions.
  Stable ART-* artifact IDs, task/work-item IDs, GAP-* IDs, and the
  `phase0-critical-exception` requirement identity remain unchanged. The
  generated manifest was rebuilt from source and the browser audit passed on
  the normalized local projection.
- **Comments returned:** this is terminology/metadata normalization, not a
  decision that any phase's definitions are semantically correct or accepted.
  The browser audit proves local projection/rendering and route assertions
  only; it is not pixel-reference conformance, independent human visual or
  accessibility review, Lifecycle-owned currentness/receipts, or publication. Shared
  package resolution and external owner gates remain pending.
- **Excludes:** changing task/artifact/gap/requirement identities; accepting
  PDP-0 through PDP-3 or Explorer; owner decisions, runtime qualification,
  Lifecycle-owned evidence/currentness, package publication, cutover, or release
  readiness.
- **Evidence:** `ACCEPT-INPUT-HARDENING-PHASE-TAXONOMY-009`; canonical phase
  ledger v2; focused active-label regression; 202 generated manifest records
  and 203 Explorer projection records at the original decision review;
  `pnpm test:experience-browser` (2026-10-07: 29 scenarios, 296 indexed
  artifacts, 47 routes × six viewports, no failed checks); authority/local
  checks; and `git diff --check`.

### PXD-010 — Approve PDP1-004 source inventory structure, with comments

- **Status:** approved for source-reconciled event, evidence, and provenance
  inventory structure only; PDP-1 semantics and phase acceptance remain
  pending.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media
  product owner and disposition the supplied four-phase hardening plan.
- **Approved:** `events.yaml` distinguishes seven MediaRuntime lifecycle
  publisher call sites and nine source-observed concrete event types from 15
  local TypeScript listener notifications; records source locations, observed
  triggers, aggregate identity/version fields, envelope/wire observations,
  and event/evidence/provenance unknowns without asserting a canonical
  taxonomy or delivery guarantee. Proto examples and test payload strings are
  correctly excluded as lifecycle publication evidence.
- **Comments returned:** the dynamic `media.job.<status>` publisher is
  bounded here to the current `COMPLETED` and `FAILED` assignments. An
  `Idempotency-Key` header, structural metadata sanitizer, HTTP success
  response, or log line does not prove durable deduplication, ordering,
  replay, semantic redaction, evidence receipt, or recovery. Event-specific
  evidence/provenance bindings and compatibility policy remain unresolved;
  F16 therefore stays open. Focused checks pass locally but are not portable
  YAML CI, Event Plane owner approval, runtime parity, or native Tools
  evidence.
- **Excludes:** canonical event names/meanings, producer authority, causal or
  ordering guarantees, retry/replay/retention/deduplication semantics,
  privacy/disclosure policy, event-specific evidence bindings, full PDP-1 or
  PDP-0 acceptance, Event Plane owner decisions, Lifecycle-owned receipts/currentness,
  publication, qualification, or release readiness.
- **Evidence:** `ACCEPT-INPUT-HARDENING-PDP1-004`; `events.yaml`,
  `evidence.yaml`, and `provenance.yaml`; runtime and client source census;
  `pnpm test:product-definition-authority` (14/14),
  `pnpm check:product-definition-authority`,
  `pnpm check:product-experience-local`, and `git diff --check`.

### PXD-011 — Approve PDP1-005 registry structure and source boundaries, with comments

- **Status:** approved for the six-registry source/observation/proposal structure
  only; Media policy semantics and PDP-1 phase acceptance remain pending.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media
  product owner and disposition the supplied four-phase hardening plan.
- **Approved:** `privacy.yaml`, `versioning.yaml`, `offline-sync.yaml`,
  `interoperability.yaml`, `authority.yaml`, and `decisions.yaml` cover the
  plan's required privacy, consent/revocation, version/history, disconnected
  operation/reconciliation, and cross-product reference dimensions while
  separating source observations from proposals and unknowns. The domain
  model now labels specification/plan/run/artifact-version separation as an
  unaccepted PDP-0 proposal.
- **Comments returned:** job version and lease fencing do not prove durable
  attempt history; startup marks recoverable jobs `FAILED` with
  `RESTART_RECONCILIATION_REQUIRED` and unknown provider outcome, which is not
  provider-outcome reconciliation. A checksum does not establish immutable
  source bytes or canonical version identity, and `sourceArtifactIds` does
  not establish versioned ancestry. PostgreSQL/S3 purge mechanisms do not
  establish all-store, backup, cache, or external-provider erasure. Offline
  queue durability, safe replay, conflict authority, consent-race resolution,
  and cross-product consumer parity remain unresolved. These registries do
  not accept those policies or guarantee runtime behavior.
- **Excludes:** semantic acceptance of privacy, identity, retention, erasure,
  version keys, immutability, attempt history, cancellation finality,
  offline/replay/reconciliation rules, compatibility, or cross-product
  consumers; specialist or independent P0-010 acceptance; external owner
  decisions; Lifecycle-owned currentness/receipts, publication, qualification, or
  release readiness.
- **Evidence:** `ACCEPT-INPUT-HARDENING-PDP1-005`; the six PDP1-005 registries
  and `DOMAIN-MODEL.md`; duplicate-key-safe parsing; source audit of runtime,
  consent, privacy, client, OpenAPI, persistence, and lifecycle records; and
  focused local authority/local checks plus `git diff --check`.

### PXD-012 — Approve per-event evidence/provenance proposal mappings, with comments

- **Status:** approved for source-observation candidate mappings across the
  seven publisher call sites and nine concrete runtime event types only.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media
  product owner and disposition the supplied four-phase hardening plan.
- **Approved:** `events.yaml`, `evidence.yaml`, and `provenance.yaml` map each
  source-observed lifecycle event to its exact MediaRuntime source location,
  candidate aggregate identity/version, source-domain record, and observed
  provenance candidates. The mappings preserve literal upload/artifact
  version values as non-record versions and retain the local TypeScript
  notifications as a separate population.
- **Comments returned:** these are proposal links to source observations, not
  committed event records, authoritative finality, delivery acknowledgements,
  durable receipts, replay/deduplication evidence, or canonical domain/version
  bindings. `media.job.cancel_requested` is explicitly not cancellation
  finality; terminal event records are not independent quality evidence.
  Event meaning, producer authority, privacy, compatibility, delivery, and
  Event Plane consumer policy remain unresolved. The source-inventory portion
  of F16 is implemented; the broader architecture/event-contract gap remains.
- **Excludes:** event semantic or policy acceptance; Event Plane/runtime
  delivery guarantees; canonical artifact version or ancestry; publication,
  qualification, Lifecycle-owned evidence/currentness, or PDP-1 phase acceptance.
- **Evidence:** `ACCEPT-INPUT-HARDENING-PDP1-004-F16`; the nine event mappings
  in all three registries; focused exact-source regression in
  `tests/product-definition-authority.test.mjs`; duplicate-key-safe parsing;
  and `git diff --check`.

### PXD-013 — Approve PDP2-001 Shared package source inventory, with comments

- **Status:** approved for source inventory and provenance structure only;
  Shared package binding remains blocked.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media
  product owner and disposition the supplied four-phase hardening plan.
- **Approved:** `media-token-aliases.yaml` records the clean inspected Shared
  revision `495663b2d6b61c270367048cec54db8a06f22d69`, the exact source
  manifest paths and `0.1.0-SNAPSHOT` versions for the ten packages named by
  PDP2-001, and Media's declared `0.1.2` dependencies on tokens, theme, and
  design-system. It distinguishes sibling source availability from immutable
  publication and verified consumer use, and does not copy Shared tokens.
- **Comments returned:** this is not evidence that `0.1.2` is published,
  compatible, installed, or consumed. The inspected snapshot must not replace
  Media's declared dependency. Binding requires authorized immutable package
  publication followed by consumer verification; no compatibility claim is
  accepted here.
- **Excludes:** Shared owner acceptance, publication, package installation,
  consumer compatibility/binding, full PDP-2 acceptance, Lifecycle-owned
  receipts/currentness, qualification, or release readiness.
- **Evidence:** `ACCEPT-INPUT-PDP2-001`; the exact source inventory in
  `media-token-aliases.yaml`; inspected clean Shared HEAD and package
  manifests; and the Media dependency declarations in
  `libs/audio-video-ui/package.json`.
- **Subsequent observation (2026-10-07):** Media's active dependencies now
  match the Shared `0.1.0-SNAPSHOT` packages. `pnpm test:shared-media-consumer`
  passed against locally packed Shared artifacts; normal workspace lockfile
  resolution, immutable release binding, design review, and Shared owner
  acceptance remain open. This does not expand PXD-013's source-inventory-only
  approval.

### PXD-014 — Approve PDP2-002 GUI registry coverage structure, with comments

- **Status:** approved for registry and proposal coverage structure only; GUI
  semantics and PDP-2 remain unaccepted.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media
  product owner and disposition the supplied four-phase hardening plan.
- **Approved:** the GUI pattern catalog represents every PDP2-002 required
  category, including dedicated review/approval, rendering, activity/attention,
  and destructive-lifecycle proposals. The new standalone proposals are
  catalogued and included in templates; the review-outputs, prepare-render,
  and review-activity screens reference their corresponding patterns and
  resolvable `media.gui.template` IDs. Shared remains owner of generic
  primitives; Media records product-specific composition only.
- **Comments returned:** state labels, actions, and operation references remain
  proposals, not canonical bindings or implementation. The source contracts
  leave review authority, state transitions, delivery/finality, destructive
  effects, and channel behavior unresolved. No artifact-delete action or
  operation is established; `media.action.revoke-authorized-consent` is only a
  proposed reference pending capability-owner approval, and scene removal is
  not artifact deletion. Shared package binding, keyboard/focus, responsive,
  accessibility, localization, and visual verification remain open. Catalog
  wording now avoids asserting job durability, source/caption immutability, or
  immutable-byte guarantees that are not accepted.
- **Excludes:** full PDP-2 acceptance; PDP2-003 visual-authority migration;
  canonical PDP-1 semantics; Shared owner acceptance or package binding;
  accessibility or visual qualification; Lifecycle-owned currentness/receipts,
  publication, production readiness, or release readiness.
- **Evidence:** `ACCEPT-INPUT-PDP2-002`; all 13 required category IDs in
  `gui/patterns/catalog.yaml`; four standalone pattern proposals; template and
  screen references; the focused pattern/template regression; `pnpm test:product-definition-authority`;
  and `pnpm check:product-definition-authority`.

### PXD-015 — Approve PDP2-004 API convention structure, with comments

- **Status:** approved for the prescribed convention-file structure only; no
  API semantics, wire contract, runtime behavior, or PDP-2 phase acceptance.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media
  product owner and disposition the supplied four-phase hardening plan.
- **Approved:** the fourteen plan-prescribed API files define proposal-level
  conventions for errors, authentication, identifiers, pagination,
  filtering/sorting, idempotency, concurrency, asynchronous operations,
  cancellation, retry/timeouts/unknown outcomes, correlation, compatibility,
  and versioning. Internal convention references are reconciled. `OpenAPI` is
  explicitly a projection of approved rules and operation bindings, not an
  independent source of product semantics.
- **Comments returned:** all rules remain proposals pending API, identity,
  platform, runtime, and relevant domain-owner review. No operation-specific
  wire/domain binding, OpenAPI parity, persistence, idempotency, retry,
  cancellation, authorization, or versioning guarantee is established.
- **Excludes:** API semantic or runtime acceptance; OpenAPI conformance; API,
  identity, or platform owner decisions; full PDP-2 acceptance; Lifecycle-owned
  receipts/currentness, qualification, publication, or release readiness.
- **Evidence:** `ACCEPT-INPUT-PDP2-004`; all fourteen files under `api/`;
  duplicate-key-safe parsing and internal-reference audit; independent
  read-only review; and `pnpm test:product-definition-authority`.

### PXD-016 — Approve PDP2-005 interface convention structure, with comments

- **Status:** approved for proposal structure and source-observation
  inventories only; no production interface or PDP-2 phase acceptance.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media
  product owner and disposition the supplied four-phase hardening plan.
- **Approved:** the CLI, SDK, Events, and Agent Tool convention files cover
  the four plan-named languages. Each of the four observed Agent Tool handler
  records declares all ten required contract fields without claiming admission
  or complete schemas. Event inventory separates nine observed runtime
  lifecycle event types from fifteen client-local notifications. CLI fixture
  commands remain distinct from an installed production CLI. The SDK/API
  terminal-state mismatch remains explicit and unresolved.
- **Comments returned:** handler identifiers are source observations, not
  canonical admission. Post-dispatch timeout or cancellation races must return
  unknown, not assert non-execution. Production CLI/SDK consumers, event
  taxonomy/owner/transport/delivery/finality, SDK status mapping, Agent Tool
  schemas/capabilities/runtime, and adversarial verification require their
  accountable owners and evidence.
- **Excludes:** production CLI/SDK or Agent Tool admission; canonical event
  semantics or delivery guarantees; runtime qualification; API/CLI/SDK/Event/
  Shared owner decisions; full PDP-2 acceptance; Lifecycle-owned
  receipts/currentness, publication, or release readiness.
- **Evidence:** `ACCEPT-INPUT-PDP2-005`; all four convention files; the
  observed event and handler source inventories; the focused regression;
  duplicate-key-safe parsing/source-reference checks; independent review;
  and `pnpm test:product-definition-authority`.

### PXD-017 — Approve PDP3-001 screen-contract v2 structure, with comments

- **Status:** approved for the required screen-contract structure and source-grounded proposal references only; no PDP-3 screen semantics or behavior are accepted.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media product owner and disposition the supplied four-phase hardening plan.
- **Approved:** all 47 canonical screens reference `media.screen-contract.v2` and the proposal schema; required surface/template/layout/component/pattern/token/domain/operation/state/entry/exit/action/responsive/fixture/verification fields are present. Existing component/pattern refs and the three exact catalogued templates are candidates, not accepted bindings. Action consequences have null operation/effect refs and explicit unresolved status.
- **Comments returned:** `surfaceId: media.surface.web` remains a candidate because the channel-to-surface mapping is not accepted. No canonical layout IDs are registered; 44 template IDs remain null; token/package, domain, operation, state/transition, entry/exit, fixture, behavior, responsive, visual, keyboard, and accessibility proof remain open. Existing inline anatomy/template/layout fields remain proposal provenance and have not been centralized; the no-screen-local-design-rule target is not fully achieved.
- **Excludes:** full screen or PDP-3 acceptance; PDP-1/PDP-2 semantics; Shared package binding; Web availability; behavior, visual/accessibility, or localization acceptance; Lifecycle-owned receipts/currentness, qualification, publication, or release readiness.
- **Evidence:** `ACCEPT-INPUT-PDP3-001`; the 47 canonical v2 screen contracts; `.product-experience/pdp-3-product-experience/screen-contract-schema.yaml`; the 47-screen regression in `tests/product-definition-authority.test.mjs`; exact template-catalog match count; structural test pass.
- **2026-10-08 source-status update:** a separate bounded Media owner review
  approves 41 exact top-level template/layout links and withholds six
  mismatches with reasons. Nested contract links, per-screen recipe binding,
  screen composition admission, behavior, Shared binding, and phase acceptance
  remain open.

### PXD-018 — Approve PDP3-002 machine-interface source registries, with comments

- **Status:** approved for exact interface inventories and proposal-level protocol records only; no wire or operation semantics are accepted.
- **Approved:** all 27 OpenAPI operationIds match the observed runtime route manifest; all 43 active gRPC RPCs across the four governed proto services have records with directly available message and streaming metadata. OpenAPI and protobuf remain projection/implementation observations. PDP-1 is the intended semantic authority only after its acceptance.
- **Decision-date comments returned:** all 27 HTTP logical-operation bindings and 19 gRPC logical-operation bindings remained unresolved; 24 gRPC source-explicit crosswalks were proposals. Route/proto membership proves neither semantic parity nor auth, state/effect, finality, privacy, idempotency, retry, cancellation, or event guarantees. Owner review found and corrected four unquoted JSON Pointer scalars in `api-registry.yaml`; `#` begins a YAML comment unless the value is quoted.
- **Excludes:** canonical wire-authority selection, PDP-1/PDP-3 semantic acceptance, API/provider owner acceptance, production support, or release readiness.
- **Evidence:** `ACCEPT-INPUT-PDP3-002`; 27 HTTP and 43 gRPC per-operation records; route-manifest identity parity; duplicate-key-safe YAML checks; `node scripts/check-media-contract-parity.mjs`.
- **2026-10-08 source-status update:** the PDP-1 gRPC proposal inventory now
  records 17 family associations and 26 unresolved RPC identities after
  removing seven health/status/metrics associations. This does not change the
  43-RPC protocol inventory, select wire authority, or accept any mapping.

### PXD-019 — Approve PDP3-003 SDK architecture direction, with comments

- **Status:** approved as the owner-selected target architecture proposal and compatibility classification only.
- **Approved:** PDP-1 logical operation → PDP-3 protocol contract → generated or implementation OpenAPI/protobuf wire projections → one generated or thin typed SDK façade. Both existing TypeScript clients and their nonconforming HTTP route families are `LEGACY_COMPATIBILITY`; preserve routes, exports, and behavior pending gates. Active protobuf sources remain observed protocols, not legacy material.
- **Comments returned:** no current client is canonical, route/request/response parity is unverified, and no SDK generator exists. Current clients include routes absent from OpenAPI/runtime registration, including operation retry/result paths. TypeScript/Vitest checks were unavailable because workspace dependencies are not installed; no install was attempted.
- **Excludes:** semantic/wire changes, generated code, consumer migration, API removal, PDP-1/PDP-3 acceptance, or production qualification.
- **Evidence:** `ACCEPT-INPUT-PDP3-003`; `sdk/client-architecture.yaml`; source-level compatibility tags; inspected types, OpenAPI, route manifest, protos, client sources and repository consumer references.

### PXD-020 — Approve PDP3-004 interface registry structure, with comments

- **Status:** approved for registry structure and source-observation inventories only; no production surface is admitted.
- **Approved:** 11 fixture CLI commands remain simulation-only; 27 SDK method records remain observations; nine runtime event types are distinct from 15 local client notifications; four Agent Tool handler records declare the required fields; 25 services are implementation observations.
- **Comments returned:** Agent Tool schema/authority/idempotency/timeout/cancellation/unknown-outcome/evidence details remain null or pending where unavailable. Event taxonomy, delivery, ordering, replay and finality are not established. Production CLI/SDK/Agent Tool consumers and cross-product service owners remain pending.
- **Excludes:** production CLI/SDK/Agent Tool admission, event guarantees, runtime/service qualification, full PDP-3 acceptance, or release readiness.
- **Evidence:** `ACCEPT-INPUT-PDP3-004`; five interface registries; duplicate-key-safe parsing and denominator/field assertions; `pnpm check:product-experience-local`.

### PXD-021 — Approve candidate channel-to-surface crosswalk for reference normalization

- **Status:** approved for candidate identifier normalization only; no channel admission or runtime support is established.
- **Authority:** the user's explicit 2026-10-06 delegation to act as Media product owner and disposition the supplied four-phase hardening plan.
- **Approved:** `surface-registry.yaml#channelSurfaceProposals` maps the nine channel IDs in PDP-0 to candidate surface IDs or, for protocol-neutral `media.channel.api`, an explicit no-direct-surface disposition. The mapping normalizes references only.
- **Comments returned:** concrete transport, product/channel admission, per-operation support, service-level gRPC mapping, integration owner acceptance, publication, deployment, qualification, and runtime availability remain pending. The legacy desktop mapping is historical-only and not active.
- **Excludes:** semantic acceptance of PDP-0/PDP-3, surface support/admission, production behavior, qualification, or release readiness.
- **Evidence:** `ACCEPT-INPUT-PDP3-005-CHANNEL-SURFACE-CROSSWALK`; PDP-0 `applications-channels.yaml`; surface registry; 148 per-step references normalized to candidate surface IDs.

### PXD-022 — Approve PDP3-005 per-step journey structure, with comments

- **Status:** approved for source-grounded per-step contract structure and proposal-reference normalization only; no journey behavior or PDP-3 acceptance.
- **Approved:** all 30 journey contracts and 130 ordered steps are structured with the plan-required surface/object/state/operation/authority/decision/transition/handoff/success/failure/degraded/recovery/postcondition/requirement/verification fields and explicit binding status. J-29 and J-30 preserve their four ordered source step IDs each. Seven exact PDP-1 logical-operation crosswalks are proposals only. A focused regression preserves all denominators and rejects bare string steps and HTTP/gRPC route promotion to canonical operation IDs.
- **Comments returned:** at least 123 canonical operation bindings remain unresolved; object/state/authority/decision/transition/handoff/requirement refs are largely empty; surface refs are candidates, not channel admission; outcomes/recovery/context are often journey-level proposals not allocated per step; degraded behavior/postconditions are incomplete; every verification remains not-run with no evidence.
- **Excludes:** semantic acceptance of PDP-1/PDP-3, full journey behavior, capabilities, wire/runtime parity, accessibility/localization, scenario execution, production channel admission, or release readiness.
- **Evidence:** `ACCEPT-INPUT-PDP3-005`; all 30 journey contracts; 130-step structural regression; duplicate-key-safe YAML validation; 148 candidate surface-reference normalizations.

### PXD-023 — Approve source-specific service contracts and preserve observed Agent Tool IDs, with comments

- **Status:** approved for repository contract disposition and identity preservation only; no external Tools acceptance or production Agent Tool admission.
- **Authority:** the user's explicit 2026-10-06 instruction to review the hardening plan as owner and approve or comment on its proposed changes.
- **Approved:** CLEAN-2 selects source-specific contract authorities rather than restoring an aggregate `service-contract.yaml`: OpenAPI, protobuf, and provider-manifest records remain distinct contract surfaces, while PDP-1 owns product semantics. Historical migration references remain historical. Preserve the four observed `av.*` handler IDs as-is; do not silently rename them to `media.*` or claim they are final canonical Tool IDs.
- **Comments returned:** the Tools Explorer's standalone proof is no longer an open Tools-side gap: `pnpm check:product-dev-explorer-standalone` passed in `ghatana-tools` on 2026-10-06 with the declared flag matching the live proof. A later local packed Media consumer passed Tools validators, package loading, render, inspect, dispatch, and proposal-only trace projection. The Vite client now exposes a dedicated Tools Review route for that bridge, but the route does not establish generic Tools hosting of Product/Explore workflows, registry publication, normal Media workspace lockfile installation, or full browser-host admission. Canonical Agent Tool naming remains subject to the accountable Tools/tool-registry owner.
- **Excludes:** semantic acceptance of PDP-1/PDP-3; aggregate contract generation; Agent Tool renaming or production admission; Media consumer/package publication; Lifecycle-owned Media currentness and receipts, publication, qualification, or release readiness.
- **Evidence:** the supplied plan's CLEAN-2, Agent Tool, and EXP-001 sections; `docs/README.md`, `docs/ARCHITECTURE.md`, `docs/DESIGN.md`, `docs/TESTING.md`, `config/provider-manifest.json`; `.product-experience/pdp-3-product-experience/agent-tools/tool-registry.yaml`; `.product-experience/pdp-2-design-interface-system/agent-tools/conventions.yaml`; and the read-only `ghatana-tools` standalone check.

### PXD-024 — Approve pinned artifact identity and display-class metadata, with comments

- **Status:** approved for stable identity and classification metadata only; no product semantics, phase acceptance, or native evidence is accepted.
- **Authority:** the user's explicit 2026-10-06 instruction to review the hardening plan as owner and approve or comment on its proposed changes.
- **Approved:** `.product-experience/artifact-identities.yaml` is the authored source for artifact IDs and the six allowed display-authority classes. The 206 IDs already committed at the reviewed base are preserved exactly; the 72 added identities are pinned literals. Relocation changes path metadata only. The generator validates class membership, rejects malformed/duplicate/unknown registry fields, checks projected-ID collision, and emits deterministic manifest/index projections.
- **Comments returned:** 60 preserved legacy IDs have the historical path-digest shape; they are retained as compatibility literals, are never recomputed, and their shape is not proof of path-independent origin. The 72 added values are explicit pinned IDs, not semantic authority. The local checker confirms inventory and structural consistency only.
- **Excludes:** semantic identity of product concepts; PDP acceptance; native currentness, receipts, owner acceptance outside this bounded metadata decision, qualification, or publication.
- **Evidence:** `tests/media-explorer-manifest-authority.test.mjs` (8 focused tests); `pnpm check:product-definition-authority`; `pnpm check:product-experience-local`; two byte-identical generator runs; and exact preservation of all 206 pre-existing IDs.

### PXD-025 — Approve minimum touch hit areas for synthetic Explorer seek controls, with comments

- **Status:** approved for local Explorer accessibility affordance only; no PDP-2 acceptance or production UI design authority.
- **Authority:** the user's explicit 2026-10-06 instruction to review the hardening plan as owner and approve or comment on its proposed changes.
- **Approved:** the synthetic Explorer source-position range and timestamp seek buttons may receive a minimum 24 CSS-pixel hit area while preserving their existing action semantics and visible track/label content.
- **Comments returned:** the approval is limited to the local Explorer projection and is grounded in the post-normalization browser audit's measured 280×10px enabled range and two approximately 25×9px enabled seek buttons. It does not establish conformance with Shared tokens, accepted PDP-2 composition, or production Media surfaces; those gates remain open.
- **Excludes:** changing the action contract or reducer semantics; product Web/CLI implementation; Shared package substitution; semantic PDP-2/PDP-3 acceptance; human visual/accessibility approval; Lifecycle-owned currentness or receipts.
- **Evidence:** the 2026-10-07 `pnpm test:experience-browser` report, which exercised 296 indexed artifacts and 282 route/viewport observations and isolated the three undersized controls after excluding hidden checkbox implementation inputs and resetting focus to a clean viewport.

### PXD-026 — Accept bounded Media owner semantic policies and execution criteria

- **Status:** delegated product-owner approval for the bounded policy decisions in MEDIA-OWNER-2026-10-07. Not full PDP phase acceptance.
- **Authority:** the user's explicit October 7, 2026 request to review, comment, approve, and resolve owner-selectable decisions.
- **Approved:** canonical four-phase source-of-truth authority (not a production deployment gate); source- and channel-aware capability disposition; migration normative-content decomposition; the distinct job/attempt/delivery state identity; non-equivalence of ACCEPTED/QUEUED, RETRYING/RETRY_PENDING and legacy CANCELLING/canonical cancellation; explicit output, partial-success and cancellation finality; preserved unknown-outcome; typed operation/transport classifications; the public MediaProductRenderer parity target; candidate-only third-party admission; and the Lifecycle input-ready transition policy.
- **Comments returned:** the prior 50 parity findings require identity-level reconciliation; 19/17/19 candidate schema-field mapping blockers remain semantic or validator gaps; the seven design authority/review gates are not waived; 47 candidate routes do not become production screens; missing installed-artifact, provider, review, licensing, proof, observer, oracle and owner-domain crosswalks remain real work.
- **Critical scoping:** one delegated product-owner decision can authorize a rule and its own semantic meaning, but does not create retroactive per-record mapping acceptance, independent P0-010 or specialist findings, license admission, vendor/Shared/Tools/Lifecycle owner consent, or evidence/currentness/closure.
- **Implementation direction:** use requirement-scoped obligations and admitted independent proof; make the Lifecycle preflight transition-capable rather than hardcoding permanent BLOCKED; validate machine and browser representation through actual public exports and typed ports.
- **Evidence:** [2026-10-07 owner decision and resolution](./reviews/2026-10-07-owner-decision-and-resolution.md); [state adjudication](./pdp-1-domain-data/state-adjudication.yaml); `ACCEPT-INPUT-MEDIA-OWNER-20261007`; `scripts/lib/media-closure-preflight.mjs`.
- **Excludes:** PDP phase CLOSED/CURRENT/READY statuses, production deployments, release certification, model or codec activation, independent accessibility or visual review.
- **Normalized dispositions:** the bounded policy scopes above are recorded individually as `ACCEPTED` under [`acceptance.yaml#ACCEPT-INPUT-MEDIA-OWNER-20261007.normalizedPolicyDispositions`](./acceptance.yaml). These dispositions do not accept leaf-level mappings, independent findings, external package consent, or phase status.
- **Separate bounded decision:** PXD-027 has its own owner-policy input, `ACCEPT-INPUT-MEDIA-OWNER-GATES-20261007`. It adds source selections and mapping criteria without accepting per-record mappings, independent reviews, external package consent, or any PDP phase.

### PXD-027 — Approve bounded semantic-source decisions for remaining PDP gates, with explicit independent-proof conditions

- **Status:** delegated Media product-owner policy approval **only**; all four PDP phase-acceptance states remain open.
- **Authority:** the user's October 7, 2026 request to resolve remaining owner decisions rather than seeking repeated approvals.
- **Approved PDP-0:** explicit Media non-goals, business intents and ownership boundaries in `pdp-0-product-truth/goals-jtbd.yaml`; exact leaf applicability types, independent actor/priority mapping criteria, source-preserving migration block decomposition and no invented numeric quality targets.
- **Approved PDP-1:** the exhaustive TypeScript source-role catalog with explicit non-admission for unqualified specialized operations, and the rule that all canonical operation *identities* require a verified exact PDP-1 semantic binding, not merely classification as a family.
- **Approved PDP-2:** simple→minimal, guided→standard, expert→rich Tools density enum selections; three presentation profiles; explicit safe progressive disclosure; **WCAG 2.2 AA as the normative target** (not certification); six recovery patterns distinguishing observer-only automatic follow-up from manually authorized effects; eight Media-defined GUI composition recipe identities bound to exact templates/patterns (not Shared publication/implementation admission).
- **Approved PDP-3 search/inspection semantics:** Media owns three permission-scoped project/artifact/job search queries and five specification/authority/evidence/trace/simulation inspector identities in `pdp-3-product-experience/search-inspection-contracts.yaml`, distinct from Tools' generic Explorer host. Their schema projections can be derived; none implies a production endpoint or accessible GUI implementation.
- **Approved PDP-3 policy:** applicable 47 GUI contracts, 30 journeys, CLI/API/SDK/event/Agent experiences must be complete and independently falsifiable; no real production Web host is required to accept definition-only semantics, while publication/release/adoption remains independently qualified. Do not accept bare proposal routes as implemented screens.
- **Approved Lifecycle strategy:** all 318 source-anchored obligations must receive actual admitted proof-case memberships, owner-qualified observers, executable oracles, current source dependencies and evidence-producer bindings. Use the physical Lifecycle Evidence Generator owner, preserving its observed legacy `ghatana-tools.evidence-generator` provider identity until owner-qualified registry migration. Empty binding or `UNLICENSED` package is not a release qualifier.
- **Comments and uncompleted checks:** The reported 383 remaining capability leaves, 349 unresolved migration blocks (133 SINGLE_SEMANTIC_CLASS, 124 MIXED_REQUIRES_DECOMPOSITION, 92 NO_NORMATIVE_CONTENT; 0 owner-reviewed), remaining PDP-0/3 field crosswalks, Agent Tool contract parity, PDP-2 Shared/adjudication and independent visual/assistive review, and Lifecycle provider licensing/receipts are still genuine work items. Approvals here cannot be fabricated into runtime evidence or currentness.
- **2026-10-08 continuation:** all three generated phase candidates were refreshed and strict checks passed; the current residual report and candidate metadata agree on semantic field blockers 4/0/10. This completes only the source-generation follow-up. Semantic blockers, independent/external approvals, Lifecycle proof, currentness, receipts, and phase acceptance remain open.
- **Evidence/decision:** [All-gate owner decision and exact exit criteria](./reviews/2026-10-07-all-gate-unblocking.md), `.product-experience/pdp-2-design-interface-system/gui/recipes/catalog.yaml`, `.product-experience/interface-parity/typed-contract-bindings.json`, `ACCEPT-INPUT-MEDIA-OWNER-GATES-20261007`.
- **Excludes:** per-leaf blanket acceptances, independent domain/legal/accessibility certifications, broad external API owner approval, production media codec/model admission, phase acceptance and Lifecycle issuance of receipts.

### PXD-028 — Approve bounded PDP-3 template/layout composition links

- **Status:** delegated Media owner decision for top-level composition links only; no screen or PDP-3 acceptance.
- **Authority:** the user's explicit delegation in the current thread to resolve appropriate Media owner-level decisions without repeated approval requests.
- **Approved:** a purpose-by-purpose review selects exact top-level `templateId` and `layoutIds` links for 41 of the 47 canonical PDP-3 screen contracts.
- **Withheld:** six mismatched template/layout pairs remain owner-review-pending, each with a source-linked reason; the 47-screen denominator is unchanged.
- **Reuse boundary:** approved Media templates and layouts provide consistent reusable composition links across screen proposals. This does not admit Shared components, screen implementations, renderer/runtime behavior, or a production UI.
- **Critical scope:** zero screen compositions are admitted. Nested `templateContract`/`layoutContract` links, per-screen recipe binding, action/effect/state semantics, Shared binding, accessibility/specialist review, and phase acceptance remain open.
- **Evidence:** `.product-experience/pdp-3-product-experience/screen-registry.yaml#compositionLinkOwnerReview`; PDP-2 GUI template and layout catalogs; `tests/pdp-2-recipe-layout-chains.test.mjs`.
- **Excludes:** per-screen recipe binding, Shared package/component approval, independent visual/accessibility review, Lifecycle currentness/receipts, and all PDP phase closure.

### PXD-029 — Approve six PDP-3 UI action to PDP-1 operation intent associations

- **Status:** owner-approved semantic intent/action associations only; no accepted cross-interface bindings.
- **Authority:** the user's explicit delegation in the current task to approve exactly six source-supported UI action → operation associations.
- **Approved:** `media.action.request-transcription` → `media.operation.transcription-submission`; `media.action.review-transcript` → `media.operation.transcript-version-read`; `media.action.correct-caption` and `media.action.align-caption-timing` → `media.operation.caption-draft-write`; `media.action.save-caption-version` → `media.operation.caption-version-write`; `media.action.compare-caption-versions` → `media.operation.caption-version-read`.
- **Scope:** semantic intent/action association only, grounded in the PDP-3 action registry and exact PDP-1 source-denominator proposal refs. The six decisions are recorded in a separate owner-intent overlay; all 14 exact refs remain proposals, the action denominator remains 146, and 132 actions without exact operation refs remain unresolved.
- **Excludes:** PDP-1 operation behavior acceptance or promotion of proposal status; transport, wire, schema, actor, authority, finality, runtime reachability, or operation behavior; accepted cross-interface bindings (count remains zero); full parity acceptance; P1-11; any PDP phase acceptance; Lifecycle currentness, receipts, or closure.
- **Evidence:** `.product-experience/pdp-3-product-experience/action-registry.yaml`, `.product-experience/pdp-1-domain-data/operations.yaml`, `.product-experience/interface-parity/operation-parity.yaml`, `ACCEPT-INPUT-MEDIA-OWNER-PDP3-ACTION-INTENT-ASSOCIATIONS-20261008`.

### PXD-030 — Resolve PDP-0 representative initiating actors

- **Status:** owner-selected actor projections only; independent PDP-0 semantic review remains pending.
- **Authority:** the user's explicit delegation in the current thread to resolve reversible Media owner-level decisions within the existing vision and requirements.
- **Approved:** the selected initiating actors recorded in `.product-experience/pdp-0-product-truth/intent-resolutions.yaml` and `journey-actor-resolutions.yaml`, including the previously ambiguous source-authored intents and journeys.
- **Scope:** choose one representative initiator from each exact source actor list so ProductDefinition can project a single `actorRef`; preserve every original collaborator `actorRef` in the source catalog and candidate model. This settles only the Media product's primary initiator convention for these combined intents/journeys.
- **Limits:** an initiating actor is not an authenticated principal, permission, accountable owner, reviewer, provider/operator binding, or runtime execution authority. The selections do not split source intents, change requirements or outcomes, establish feature/channel admission, qualify any operation, or prove implementation.
- **Evidence:** `.product-experience/pdp-0-product-truth/intent-resolutions.yaml`, `.product-experience/pdp-0-product-truth/journey-actor-resolutions.yaml`, `.product-experience/pdp-0-product-truth/goals-jtbd.yaml`, `.product-experience/pdp-0-product-truth/journey-catalog.yaml`, and `tests/media-product-definition-resolved-intents.test.mjs`.
- **Excludes:** P0-010 independent review; PDP-0 or any phase acceptance/closure; Lifecycle currentness, receipts, or closure.

### PXD-031 — Classify four legacy SDK methods as non-domain operations

- **Status:** owner-approved source-role classifications only; no client or route admission.
- **Authority:** the user's explicit delegation in the current thread to resolve appropriate Media owner-level decisions within the existing vision and requirements.
- **Approved:** `AudioVideoClient.getServiceStatus` and `getAllServicesStatus` are `TRANSPORT_ONLY` health observations over configured service `/health` endpoints; `addEventListener` and `removeEventListener` are `CLIENT_ONLY` in-process listener registration/removal.
- **Scope:** these four exact public method identities have source-backed non-operation dispositions in the SDK parity inventory. The remaining 14 SDK family associations are proposals and 10 public methods remain unresolved; all method identities and parser artifacts remain in the source denominator.
- **Limits:** classification does not establish successful health semantics, provider availability, Media API routes, logical operation bindings, delivery/finality, client conformance, or production SDK admission.
- **Evidence:** `libs/audio-video-client/src/index.ts#AudioVideoClient.getServiceStatus`, `#AudioVideoClient.getAllServicesStatus`, `#AudioVideoClient.addEventListener`, and `#AudioVideoClient.removeEventListener`; `.product-experience/interface-parity/operation-parity.yaml#typedInterfaceIdentityDispositions.sdk`; `.product-experience/pdp-1-domain-data/operations.yaml#sourceDenominators.sdkMethods`.
- **Excludes:** SDK/API owner acceptance, P1-11, wire or runtime qualification, any PDP phase acceptance, and Lifecycle currentness, receipts, or closure.

### PXD-032 — Preserve Lifecycle denominator coverage for the progress-indicator component proposal

- **Status:** bounded Media-owner denominator decision only; component proposal and PDP-2 acceptance remain open.
- **Authority:** the user's explicit delegation to resolve appropriate Media-owner decisions, as coordinated by the parent task.
- **Approved:** add `media.pdp-2.requirement.media.component.progress-indicator` as a REQUIRED PDP-2 closure obligation because `media.component.progress-indicator` is now an authored Media source contract included in the phase projections and reuse inventory.
- **Scope:** preserve one required closure obligation per authored/projected component-contract record. The denominator becomes 319 total obligations, including 74 PDP-2 obligations. The new obligation source-ref is exact and source-resolvable.
- **Limits:** this adds a source proposal to the required denominator only. It does not admit the component, assert its implementation or conformance, provide a case/provider/observer/oracle/receipt, or satisfy any proof route.
- **Evidence:** `.product-experience/pdp-2-design-interface-system/component-contracts.yaml#/components/media.component.progress-indicator`, `libs/audio-video-ui/src/components/MediaProgress.tsx#MediaProgressProps`, `config/closure/media-product-definition/obligations.json`, and `tests/media-obligation-denominator-audit.test.mjs`.
- **Excludes:** PDP-2 acceptance, Shared publication/licensing/owner approval, independent accessibility/design review, Lifecycle proof admission/currentness/receipts, and any PDP phase closure.


### PXD-033 — Classify exact migration structure and crosswalk blocks without semantic acceptance

- **Status:** bounded Media-owner classification only; P0-03 and all product-semantic acceptance remain open.
- **Authority:** the user's explicit delegation to resolve appropriate owner-level decisions within the established product vision, coordinated through the parent task.
- **Approved:** classify only the 86 exact migration-review item IDs recorded under `MEDIA-OWNER-2026-10-08-NONNORMATIVE-01`: 18 as `EXECUTION_ONLY` and 68 as `EVIDENCE_REFERENCE`. These cover table headers, horizontal separators, an explicitly non-implementation example cue, document/review provenance, navigation context, and Appendix A section/task-ID crosswalk rows.
- **Effect:** the migration ledger now distinguishes 86 bounded non-normative classifications from 263 unresolved semantic-content items. The existing 124 mixed blocks and 133 single-class proposals remain unresolved; six non-normative proposals are not covered. Semantic owner-reviewed/accepted count remains zero.
- **Limits:** crosswalk target meanings remain unresolved. Task IDs do not transfer receipts or establish task completion, semantic equivalence, implementation, acceptance, or Lifecycle evidence. MPSEM-0001 is covered only by its existing exact lines 4–5 metadata slice; its status and authority-phase assertions remain unresolved. The historical master-plan source pin stays stale and P0-03 remains open.
- **Evidence:** `.product-experience/pdp-0-product-truth/migration-semantics-review.yaml#MEDIA-OWNER-2026-10-08-NONNORMATIVE-01` and `tests/media-migration-semantics-ledger.test.mjs` exact-ID regression.

### PXD-034 — Select the internal validation reference profile

- **Status:** accepted bounded Media owner planning selection; R-05 remains partial.
- **Authority:** the user's 2026-10-08 delegation to implement the owner plan and review appropriate owner decisions.
- **Review:** version 1 explicitly disables commercial use, public distribution, external deployment and consumer cutover. Source/build/SBOM identities are unbound; all dependency admission classes are `NOT_ADMITTED`. The eight production gates require separate provenance, licensing, qualification, security, runtime, compatibility, owner and independent evidence.
- **Approved:** `config/release/internal-validation-only.json` as a noncommercial reference profile for local source validation, deterministic contract/fixture tests and isolated test doubles; the production admission checklist is an input for future review.
- **Evidence:** `docs/qualification/R-05-release-profile-admission.md` and `tests/media-release-profile.test.mjs` (2/2 pass in this execution).
- **Excludes:** any immutable release candidate, commercial release, external effects, deployment, cutover, license/model/codec/provider admission, independent certification, Lifecycle receipt or PDP phase closure.

### PXD-035 — Accept six exact PDP-1 rule projections and four measurement definitions

- **Status:** accepted bounded source mappings; full P0-05/P0-06 and independent acceptance remain open.
- **Authority:** the user's 2026-10-08 delegated Media owner review.
- **Reviewed and approved:** `MEDIA-DOMAIN-RULE-001` through `006` project only the existing PDP-1 `ownerAcceptedPolicyDecisions` keys `machineScopedStateIdentity`, `requestReceiptIsQueuedJob`, `unknownOutcomeRule`, `completedRule`, `cancelledRule` and `partialSuccessRule`. Each retains source authority, violation, trust scope, owner and fail-closed response. The proposed retry-eligibility rule was withheld because its cited source was not an accepted decision.
- **Measurement scope:** the four exact `successMeasureContracts` in `goals-jtbd.yaml` define metric, unit, population, criterion and evidence method for the existing four business intents. Baselines and qualification remain `NOT_EVALUATED`, targets remain `NOT_SET`; exact capability/profile applicability and independent calibration remain open.
- **Evidence:** `constitution.yaml#domainRules.records`, `goals-jtbd.yaml#successMeasureContracts`, `pdp-1-domain-data/state-adjudication.yaml#ownerAcceptedPolicyDecisions`, and source/projection regressions.
- **Excludes:** new operation/state equivalence, transition admission, qualified measurements, numeric performance promises, runtime/provider admission, independent review, phase closure and Lifecycle proof.

### PXD-036 — Select exact J-29/J-30 intent and view references

- **Status:** accepted exact definition links only; P3-03 remains partial.
- **Authority:** the user's 2026-10-08 delegated Media owner review.
- **Review:** J-29 loss detection and bounded return use `review-activity`; fencing and reconciliation use `job-status`, under the authored `recover-live-session` intent. J-30 scope and profile inspection use `check-processing-options`, unknown-dimension checks use `check-processing-readiness`, and the eligible-result step uses `choose-eligible-processing-option`, with their authored corresponding intents. All eight referenced screen contracts exist and their purposes cover these observation/recovery steps.
- **Approved:** the eight explicit step intent/view/screenContractRef selections, preserving all 130 ordered steps.
- **Excludes:** operation, action, authority, guard, transition, execution, recovery finality, scenario verification, screen admission or independent acceptance. An observation view does not implement fencing or authorize a fallback.
- **Evidence:** the J-29/J-30 journey contracts, screen contracts, journey registry and `tests/pdp-3-screen-journey-crosslinks.test.mjs`.

### PXD-037 — Resolve the six withheld screen composition links

- **Status:** accepted top-level definition links only; no screen composition admission.
- **Authority:** the user's 2026-10-08 delegated Media owner review.
- **Review:** the former choices confused diagnostics with task setup, composition editing with render preparation, record inspection with time-based editing/comparison, workspace settings with consent, and project navigation with a workbench. New central catalog grammar follows the authored region purpose and reading order rather than renaming those mismatches.
- **Approved:** `check-processing-readiness` → operational-readiness template/layout; `compose-media` → media-composition template and media-workbench layout; `inspect-media` and `inspect-provenance` → record-detail template/layout; `review-workspace-settings` → workspace-settings template/layout; `work-in-project` → project-overview template/layout. The five new templates and three new layouts are reusable source definitions, with referenced patterns and recipe chains subject to source validation.
- **Effect:** 47 current exact top-level composition links are selected; zero withheld. PXD-028's original 41 approvals retain their scope; only its six withheld mappings are superseded by this decision.
- **Evidence:** PDP-2 template/layout/pattern/recipe catalogs, PDP-3 screen registry and six screen contracts, `tests/pdp-2-recipe-layout-chains.test.mjs`.
- **Excludes:** screen-composition admission, Shared executable/component binding, production behavior, visual or assistive-technology acceptance, PDP-2/PDP-3 acceptance, Lifecycle currentness or phase closure.

### PXD-038 — Preserve every source-authored obligation in the dynamic census

- **Status:** accepted source inventory correction only; no proof admission.
- **Authority:** the user's 2026-10-08 delegated Media owner review and the plan's prohibition on silently dropping authored obligations.
- **Review:** `main@355d50e` already contained `media.domain.caption-version` and the five operations `caption-draft-write`, `caption-version-read`, `caption-version-write`, `transcript-version-read` and `transcription-submission`, but the 319-row obligation inventory omitted them. Nine new PXD-037 design records also require coverage: three layouts, one multitrack pattern and five templates.
- **Approved:** derive required obligation identities and phase membership from the actual canonical source collections; retain all previous IDs, add omitted/new source records and refresh source-only input fingerprints. The initial corrected population is 334 (38/136/83/77); further genuinely authored records must also be enumerated.
- **Evidence:** direct HEAD source comparison, `scripts/lib/media-obligation-denominator-audit.mjs`, `scripts/generate-media-lifecycle-source-inputs.mjs`, denominator and isolated generator negative tests.
- **Limits:** a refreshed source fingerprint records an input snapshot only. Changed candidate proof fingerprints invalidate prior results pending rerun and review. Case, provider, observer, oracle and receipt admission remain external and unchanged.
- **Excludes:** semantic acceptance of the added records, case fabrication, provider admission, independent review, Lifecycle currentness/receipts and phase closure.

### PXD-039 — Adjudicate three exact migration process rows

- **Status:** bounded classification only; P0-03 remains partial.
- **Authority:** the user's 2026-10-08 delegated Media owner review.
- **Reviewed and approved:** MPSEM-0044 (historical line 120, REV-24 implementation-task detail guidance), MPSEM-0064 (line 162, “The new repository must create and enforce:”) and MPSEM-0301 (line 692, “The API contract must specify:”) are `EXECUTION_ONLY` task guidance or structural lead-ins. These exact rows establish no product behavior or acceptance; all following concrete boundary/API claims require their own review.
- **Withheld:** MPSEM-0001's metadata slices retain their earlier scope while product/status/authority claims remain unresolved; MPSEM-0062's dependency direction and MPSEM-0066's boundary authority cannot be dismissed as non-normative metadata.
- **Effect:** PXD-033's exact 86 classifications are unchanged. Three additional exact classifications bring the cumulative non-normative population to 89 and leave 260 semantic items unresolved within the original 349 structural observations.
- **Evidence:** `migration-semantics-review.yaml#ownerDecisionOverlay.additionalBoundedClassificationDecisions`, exact item texts/source locations and migration regression tests.
- **Excludes:** adjacent normative assertions, dependency equivalence, boundary/API semantic acceptance, master-plan pin acceptance, task completion, independent review or phase closure.

### PXD-040 — Accept three exact principal-scoped read contracts

- **Status:** accepted bounded Media query semantics; no family-wide operation or phase approval.
- **Authority:** the user's October 8, 2026 delegation to implement and decide Media-owned semantics.
- **Reviewed:** `inspect-upload`, `inspect-artifact`, and `inspect-job` individually against their GET OpenAPI identity, `MediaHttpHandler` principal-scoped calls, and `MediaRuntime` direct tenant-store lookup followed by owning-principal filter; principal-less public runtime overloads fail closed. An inaccessible identity and an absent identity both return 404 within caller scope.
- **Approved:** version 1 QUERY contracts in `operations.yaml#individualOperationContracts.records` carry tenant, principal and resource identity; reads observe a stored projection without mutating domain state. Metadata grants no processing, byte-retrieval, rights or delivery permission. A missing job is never proof of no external effect, and a status observation is never an authoritative reconciliation/currentness receipt.
- **Alternatives rejected:** tenant-only public reads expose other principals' records; treating 404 as global nonexistence or a failed job invites unsafe replay. The trusted internal tenant-only store API remains distinct from the principal-scoped public runtime/transport contract.
- **Evidence:** `tests/media-canonical-read-contracts.test.mjs` executes source binding and adversarial missing-principal/renamed-route/false-finality/non-scoped-approval cases; `MediaRuntimeActiveTest` executes actual local runtime isolation. Tests are local evidence and remain subject to their recorded run outcomes.
- **Excludes:** production authentication/delegation qualification, unrestricted metadata access, Shared publisher approval, HTTP/SDK/gRPC equivalence, independent review, native Lifecycle admission/receipts, broader task completion or release.

### PXD-041 — Reject unsafe legacy SDK retry and classify the DI adapter

- **Status:** accepted bounded Media compatibility disposition.
- **Authority:** the user's October 8, 2026 delegated Media product/contract authority.
- **Reviewed:** no runtime or OpenAPI route serves the legacy SDK retry POST; attempt, current rights/policy, budget and unknown-effect reconciliation cannot be inferred from a request ID. The scene-text adapter maps Media source/version/frame/time around the Document Intelligence v1 provider port.
- **Approved:** legacy `retryOperation` and handle `retry` remain source-compatible methods that reject with `MediaOperationNotAdmittedError` before network dispatch. The adapter is `NOT_ADMITTED` to Media OpenAPI and does not create a Media OCR route. Its observed external client version `0.1.0` and extraction SNAPSHOT peer mismatch remain unqualified.
- **Alternative rejected:** sending a POST to a nonexistent route and interpreting retry as a new safe attempt would assert behavior the server does not own. A similarly named Media route cannot substitute for the DI protocol.
- **Evidence:** client retry tests assert zero fetch calls; exact SDK identity/parity negative tests retain DI provenance and no Media route admission.
- **Excludes:** an implemented canonical retry API, public DI package consumption/admission, external owner approval, model/runtime qualification, independent review or Lifecycle/phase/release acceptance.

### PXD-042 — Bind job request replay to the complete immutable payload

- **Status:** accepted exact Media submission idempotency invariant; full command/authority and runtime qualification remain open.
- **Authority:** the user's October 8, 2026 delegated Media owner review.
- **Reviewed and approved:** `(tenantId, requestId)` binds one logical job to a version-1 SHA-256 fingerprint of its request context, artifact, job type, governance, parameters and ordered structured provider identity/version/model descriptors. Matching replay returns the existing job without redispatch; a mismatched or absent legacy fingerprint fails closed. Job state/version transitions preserve that immutable fingerprint.
- **Concurrency:** local publication is atomic; persisted uniqueness scopes to tenant/request ID. Cancellation confirmation losing a compare-and-swap rereads canonical terminal state rather than overwriting completion. Storage failures are not cancellation conflicts.
- **Alternatives rejected:** comparing artifact/type alone silently reuses a job for changed parameters or governance. Guessing legacy payloads cannot prove replay safety. Provider-name delimiter concatenation and lossy Unicode encoding cannot establish distinct request identities.
- **Evidence:** exact fingerprint, concurrent local-store, runtime cancellation/replay, and PostgreSQL state/migration tests; their recorded verification outcomes control implementation evidence. V008 preserves old rows with nullable fingerprints, explicitly denying their replay.
- **Excludes:** accepted project/rights/budget policy, trusted transport identity, new retry attempts, provider/model licensing or qualification, production failure/soak evidence, independent review, native Lifecycle admission/receipts or release.

### PXD-043 — Enforce upload ownership at the mutation boundary

- **Authority:** explicit October 8, 2026 delegated Media owner authority.
- **Approved scope:** existing upload append and finalize commands require tenant, authenticated principal and upload identity at the runtime/store boundary. Local ownership checks occur under the upload lock; PostgreSQL checks the locked row before byte mutation or finalization claim. Deprecated principal-less entrypoints fail closed.
- **Alternatives rejected:** an HTTP-only preflight read cannot protect direct runtime callers or establish authority inside the storage mutation boundary; deriving the caller from the stored owner would fabricate authorization.
- **Evidence:** actual local and PostgreSQL wrong-principal/cross-tenant tests verify unchanged progress and owner success; HTTP passes its authenticated principal to the same APIs.
- **Excludes:** production identity, current policy/consent/budget authorization, full upload command acceptance, storage qualification, independent acceptance or Lifecycle receipts.

### PXD-044 — Bind the existing SDK artifact getter to the canonical read

- **Authority:** explicit October 8, 2026 delegated Media owner authority.
- **Approved:** existing `MediaOperationClient.getArtifact` uses `getMediaArtifact` GET `/api/v1/artifacts/{artifactId}` and the exact twelve-field runtime observation DTO, scoped to configured tenant/principal. Invalid shape, classification, size, digest, timestamp or scope fails closed. A scope-safe 404 retains its error/status/correlation and does not prove global absence.
- **Compatibility decision:** return `CanonicalMediaArtifactObservation`; document the source type migration instead of fabricating legacy domain kind/status/version/provenance aliases from absent wire fields. No new operation identity is introduced.
- **Evidence:** client 53-test suite, typecheck/build and wrong-scope/malformed/no-principal/404 tests. The previous unserved legacy artifact path is retained in the historical checker census as replaced, not active.
- **Excludes:** content retrieval, current rights or immutable domain-version qualification, production authentication, full interface parity, independent acceptance and Lifecycle receipts.

### PXD-045 — Replace three unserved SDK upload paths with actual runtime wire behavior

- **Authority:** explicit October 8, 2026 delegated Media owner authority.
- **Approved bounded compatibility migration:** existing create/upload-part/complete methods use the runtime upload paths and exact DTOs, configured tenant/principal, zero-based chunk sequence and bodyless completion. Legacy aliases are rejected; migration is documented. SDK sends the requested create idempotency header but does not infer replay support from that header; chunks are never automatically replayed after a lost acknowledgement.
- **Evidence:** client 69-test suite, typecheck/build, exact body/header/sequence/response and one-dispatch lost-ack tests. Three replaced routes remain in the historical 51-finding census; source convergence does not establish command acceptance.
- **Unresolved discrepancy:** OpenAPI declares create/completion payload-hash idempotency while the current runtime does not bind the create key or expose a completion request-key contract. Exact authority, replay, provider/storage qualification and complete upload command semantics remain unadmitted.
- **Excludes:** full operation/interface parity, production host identity, rights/budget authority, independent review, native Lifecycle receipts or release.

### PXD-046 — Define the existing upload commands with bounded replay and expiry semantics

- **Authority:** explicit October 8, 2026 delegated Media Product Semantic Owner authority.
- **Approved definition:** begin binds tenant, owning principal and caller key to the immutable full versioned request fingerprint. Equal replay returns the original session and its observed progress; unequal payload rejects with HTTP 400 before another upload is created. New chunks are contiguous; manual prior-index replay requires a persisted matching index/length/digest receipt and makes no second write. Conflicting chunks or upload state return HTTP 409. Lost acknowledgements remain unknown and never authorize automatic SDK mutation replay.
- **Completion:** an unexpired OPEN upload must have all expected bytes and the expected SHA-256 before finalization. Persist the original artifact identity before moving/claiming the effect; repeats return that identity. Completion has no body or caller request key. An artifact receipt does not grant rights, consent, publication or current availability. Begin/completion event attempts occur only on new store transitions; this is not an outbox or exactly-once delivery guarantee.
- **Evidence and limits:** actual Local and PostgreSQL scoped replay/concurrency tests support the bounded source behavior. Local v2 chunk manifests also verify stored segments and reject malformed, missing or inconsistent receipts; PostgreSQL duplicate acknowledgements compare its persisted receipt. Reopening/store recreation is distinct from process-kill, fsync, cross-process storage, load/soak and production durability qualification. Legacy or uncertain state fails closed.
- **Acceptance boundary:** these are Media-owned definitions for three existing commands, not complete operation or cross-interface admission. Trusted host identity, current policy/rights/consent, public artifact binding, provider/storage qualification, independent acceptance, native Lifecycle receipts and release remain open. `runtimeAdmission` stays `NOT_ADMITTED`; original 71-task Done criteria are unchanged.

### PXD-047 — Complete component definition source and reuse dispositions

- **Authority:** the user's October 8, 2026 delegated Media owner authority, with the corrected scope limited to PDP-0 through PDP-3 product definition.
- **Approved definition:** individually retain the 31 existing component contracts and bind each exact role, anatomy, keyboard and accessibility authority to its PDP-2 record. Three existing exported contracts (MediaProgress, MediaTaskFlow, VoiceProductionWorkflow) retain their exact public export and required-prop source observations. The other 28 remain explicit contract-only Media compositions; an observed screen fragment or a similarly named foreign widget does not establish a reusable component implementation.
- **Reuse decision:** generic primitives stay Shared-owned. Native measured progress preserves CSP and unknown-amount semantics; generic Shared progress/stepper behavior does not replace Media finality or host-gated navigation. Phrase and stem category labels remain textual; existing local palettes are not accepted categorical visualization authority.
- **Alternatives rejected:** marking every source fragment reusable would fabricate public props and compatibility; removing contract-only families would silently narrow the product; requiring production implementation before defining these components would conflate definition with activation.
- **Verification:** exact denominator, unique component IDs, contract references, public export/prop evidence, role and accessible interaction closure must pass the source validator; missing, duplicate, forged-admission and stale export/prop mutations must fail.
- **Excludes:** complete canonical action authority, implementation admission, Shared package-owner or distribution approval, independent visual/screen-reader conformance, native Lifecycle receipts, phase acceptance and production/release qualification. These gates retain their real owners.

### PXD-048 — Accept the four business measurement definitions and their direct projection

- **Authority:** delegated Media Product Semantic Owner authority; product definition scope only.
- **Approved definition:** the four original business measures retain exact IDs and business-intent descriptions. Each defines finite outcome/capability/profile-axis source traces, a frozen profile/cohort inventory, numerator, denominator, 100-times-ratio percentage, evidence method and acceptance criterion. Failed, blocked and untested selected units remain in the denominator; zero population is NOT_APPLICABLE and incomplete population is NOT_EVALUATED. Trace leaves do not alias logical operation identity or enumerate an admitted runtime population.
- **Baseline and target:** unknown baseline, unset profile-specific numeric target, and unqualified population remain explicit. Those are honest measurement-definition values, not omitted schema meanings. Calibration, qualified observations and profile-owner target selection govern subsequent measured claims.
- **Alternative rejected:** requiring a deployed host, production benchmark or admitted model to define this measurement grammar would confuse definition and activation. Treating generated records as a measured baseline or inventing a universal target would fabricate evidence.
- **Projection acceptance:** exact validated source contracts map to public SuccessMeasure fields; rich applicability and calculation text stays source-linked inside the schema-supported metric string. No new generic schema fields or capabilities are introduced. Negative tests reject missing/duplicate IDs, guessed capability/profile references, missing numerator, invalid percentage and forged measured qualification.
- **Excludes:** completeness of all capability/quality crosswalks, actual measured success, scientific calibration, qualified target/baseline, independent PDP-0 assessment, Lifecycle receipt or phase closure.

### PXD-049 — Accept the bounded J-02 upload and verification definition

- **Authority:** user-delegated Media product-definition authority; no implementation work is authorized by this decision.
- **Identity:** define upload identity as `(tenantId, uploadId)` with owning principal and a separate `(tenantId, principalId, idempotencyKey)` request identity. An artifact has `(tenantId, artifactId)` content identity; its immutable version and policy disposition remain distinct from upload progress, project attachment, storage location and access authority.
- **Legal edges:** RECEIVING reaches VERIFYING only after completion records exact expected bytes and full digest for the same source. Storage COMPLETED is not AVAILABLE. Verification promotion requires records for exact source/version, expected size/full integrity, admitted format/security checks and current purpose-scoped rights/consent/retention/policy decisions from their governing authorities. Missing or unknown checks cannot promote; a policy-directed quarantine is distinct from rejection, expiry and physical erasure. A verification-job observation alone cannot advance artifact state.
- **Recovery action:** the existing resume action is an ordered compound workflow: inspect the same upload, recheck current scope/authority/source/state, require explicit confirmation, append only remaining contiguous parts, and complete within the recorded scope. Inspection is a query and does not itself resume transfer. Unknown creation/finalization cannot authorize automatic mutation replay or a successor identity. FINALIZING, COMPLETED, ABORTED and EXPIRED do not authorize new parts. Explicit reconciliation of completion may use the same stable completion identity under PXD-046, never infer a new artifact or current rights.
- **Experience definition:** bind the five existing J-02 steps to exact source objects, actions, operation slices, guarded transition scope and step-specific failure/recovery oracles. Navigation and read observations have an explicit no-transition disposition rather than a fabricated state edge. A host that cannot supply a verification job or admitted policy result must disclose that limitation.
- **Alternatives rejected:** treating a receipt as a usable artifact would bypass required verification; matching operation names would obscure compound action effects; leaving a delegated Media definition undecided solely because a production host is absent would confuse definition and implementation.
- **Excludes:** actual verification issuers or rights clearance, trusted authentication, runtime/transport admission, production host, durability/security qualification, independent phase assessment, native Lifecycle evidence/receipts and release. PXD-026 through PXD-039 retain their original scopes.

## PXD-050 — Bounded J-02 capability definition bindings

**Decision:** Accept the exact source mapping for the existing `media.artifact.upload`, `media.artifact.upload.resume`, and `media.artifact.inspect` leaves to J02-2, J02-3 and J02-5 and their individual PDP-1 slices. Authority is the user's delegated Media product semantic ownership, limited to product definition. Same-upload resume is inspect, recheck current authority/source/state, explicit confirmation, remaining contiguous parts, then completion. Metadata inspection is read-only and does not perform verification.

**Sources:** `pdp-0-product-truth/capability-leaf-review.yaml#leaves[].ownerDefinitionSlice`; `pdp-1-domain-data/operations.yaml#individualOperationContracts`; `pdp-3-product-experience/journey-contracts/upload-import-and-verify-artifact.yaml`; `tests/media-j02-capability-leaf-definition.test.mjs`.

**Alternatives and exclusions:** Reject treating remote import as local upload or artifact inspection as verification-job observation. Exact immutable version identity remains required product meaning; the observed artifactId-only wire response does not prove versionId. Transfer preservation constraints remain applicable while transformation quality/delivery profiles are not selected. Resource, execution, reproducibility qualification and broader leaf applicability remain open. This accepts three scoped definition bindings, not full leaf coverage, runtime, independent review, phase closure or a denominator reduction.

## PXD-051 — Bounded upload/artifact interface definition grammar

**Decision:** Accept source-specific interaction definitions for five existing HTTP upload/artifact identities and their exact SDK methods, plus the existing artifact-inspect CLI read. Require exact tenant/principal/request binding, scoped result/error meaning, same-identity unknown-outcome reconciliation and separate transfer/verification/availability finality. Resume is a user-confirmed compound workflow, not another route. Authority is delegated Media definition ownership.

**Sources:** `pdp-2-design-interface-system/action-finality-grammar.yaml#boundedUploadArtifactSlice`; `pdp-3-product-experience/api/operations/{beginMediaUpload,getMediaUpload,appendMediaChunk,completeMediaUpload,getMediaArtifact}.yaml`; SDK and production CLI registries; current OpenAPI and SDK declarations. Exact interaction tests and adversarial parity checks remain required.

**Alternatives and exclusions:** Reject route-name-only equivalence and mapping the unrelated registered inference Agent Tools to upload or artifact reads. No current registered Agent Tool matches this slice; no upload CLI command, gRPC identity or event equivalence is invented. No artifact wire versionId or content-access/rights/AVAILABLE proof is inferred. Source-defined interface support does not admit runtime, host identity, durability, immutable package distribution, independent parity or full PDP acceptance.

## PXD-052 — Explicit effect, finality and manual recovery definitions

**Decision:** Accept typed definition semantics for the selected existing upload/artifact actions and the five existing recovery narratives. Project only directly authored effect kinds, unconditional boolean reversibility and confirmation/finality meaning. Retain conditional or unknown reversal guards without narrowing them to a public boolean. Manual correction, alignment, rights restoration, uncertain-job reconciliation and version-conflict resolution require explicit user/authority action and never automatically replay an external effect.

**Sources:** `pdp-3-product-experience/action-registry.yaml#actions[].actionDefinitionSemantics`; `recovery-finality-contracts.yaml#contracts[].definitionSemantics`; `experience-source-bindings.yaml`; exact public ExperienceSpecification effect/finality/recovery schema; `scripts/lib/media-experience-definition-mapping.mjs` and its adversarial tests.

**Alternatives and exclusions:** Reject claiming that a remote read, its disclosure or audit trail can be undone merely because the user can leave an observation view. Reject merging unknown upload recovery with unknown job recovery. Attachment defines an immutable new project reference/revision and has no accepted canonical operation binding in this slice. The public definition projection is not executable behavior, scenario qualification, rights approval, independent acceptance, Lifecycle admission or phase closure. The original action, recovery and journey populations are preserved.

## PXD-053 — Exact historical journey table-header classification

**Decision:** Classify only MPSEM-0558's complete header unit `| Journey ID | Complete outcome and critical exceptional path |` as structural evidence with no normative product assertion. The exact unit occurs at pinned historical line 1295 and current line 1309 of `docs/migration/expert-reviewed-master-plan.md`. It is already outside the original 349 structural observations and the 260 unresolved semantic items; this separate bounded review does not increment the original 89 classifications or reduce unresolved semantics.

**Sources:** `pdp-0-product-truth/migration-semantics-review.yaml#ownerDecisionOverlay`; `tests/media-migration-j02-source-claim.test.mjs`; historic master-plan commit `e62514f94c45a4ecbc438d26298bf82b6a6f3d69` and current source digest recorded in the register.

**Alternatives and exclusions:** Reject accepting neighboring journey requirements or all J-02 meaning from this table header. MPSEM-0557 and MPSEM-0560 remain independently unresolved; the latter retains remote-import and wire-version-identity gaps despite bounded upload/recovery definition sources. Historical source pins stay stale. No semantic equivalence, runtime behavior, independent review or phase acceptance is inferred.

## PXD-054 — Canonical J-01 project definition contracts

**Decision:** Under delegated Media semantic ownership, accept three required slices for the existing J-01: create-project, list-projects and inspect-project. Creation atomically establishes one ACTIVE project, an empty immutable COMMITTED initial revision, and its matching head. Trusted tenant/principal, currently authorized workspace and current project policy govern the effect. Preserve the submitted nonblank title and bind the opaque request key to its exact workspace/title payload. Matching replay returns the original receipt; mismatching replay conflicts. Unknown outcomes retain the original key and require reconciliation, including when deduplication evidence is unavailable.

**Sources and acceptance:** `pdp-1-domain-data/operations.yaml#individualOperationContracts`, project/revision objects, initial state meanings and action contracts; `tests/media-j01-project-operation-definitions.test.mjs`; existing J-01 and project capabilities. These three individual obligations are necessary refinements of an existing journey, taking the enumerated population from 344 to 347 without adding a capability, journey or operation family. Their proof route is authored contract checks followed by independent PDP-1 review and native Lifecycle admission.

**Rejected alternatives and limits:** A current-head read cannot replace the original initial revision in a creation receipt. An empty scoped list or absent reconciliation result cannot prove no creation occurred. Queries neither grant authority nor admit artifact content. No archive/restore or draft-commit transition, transport endpoint, runtime implementation, policy provider, durability qualification or external acceptance is selected. Detailed title/resource limits remain unqualified and do not establish complete per-operation bounds.

## PXD-055 — Four-step J-01 experience definition

**Decision:** Accept exact operation, authority, object, state, failure and recovery bindings for the four ordered J-01 steps. Identity/context handoff precedes protected project reads; project creation ends the journey once its authoritative atomic receipt is established. The fifth registered screen, create-media, is an optional continuation after completion and adds no step. Create has an explicitly irreversible effect and receipt-bound confirmation; remote project reads retain unknown reversibility rather than an invented undo boolean.

**Sources and acceptance:** `pdp-3-product-experience/journey-contracts/first-use-and-project-creation.yaml`, its five screen contracts, action registry and `experience-source-bindings.yaml#j01StepBindings`; `tests/media-j01-definition-semantics.test.mjs`. Project only the exact create effect/finality definitions. Existing 30 journeys, 130 steps and 146 actions remain unchanged.

**Limits:** Initial aggregate creation is not a fabricated existing-state transition. Shared authentication and host identity remain qualified by their real owners. This accepts source definitions only, excluding rendered/assistive-technology behavior, runtime, independent experience assessment, Lifecycle receipts and phase closure.

## PXD-056 — J-01 interface interaction grammar

**Decision:** Accept the four step-to-operation relations and exact request, scoped result/error, duplicate/conflicting identity, authoritative finality and same-request unknown-outcome grammar. The three canonical operation slices define intent while current HTTP, SDK, CLI and Agent Tool implementations remain unbound. Shared identity/context handoff requires its own qualified contract.

**Sources and acceptance:** `pdp-2-design-interface-system/action-finality-grammar.yaml#boundedProjectSetupSlice`; `tests/media-j01-project-setup-grammar.test.mjs`, checked against PDP-1 slices and the four actual J-01 steps.

**Limits:** Matching names are not behavior parity. No endpoint, method, command, tool, event or host availability is invented. No independent interface acceptance, native Lifecycle receipt or phase closure is asserted.

## PXD-057 — Component source-definition case catalog

**Decision:** Accept 31 authored case identities for the existing 31 component obligations, each bound to its exact component source index and an executable parameterized source test. Positive binding checks and stale-role, missing keyboard source, forged implementation admission and missing-component negative assertions establish partial source-definition evidence only.

**Sources and acceptance:** `tests/media-component-definition-proof-cases.test.mjs`, existing component contracts and definition bindings, `config/closure/media-product-definition/l02-source-case-links.json` and obligations. Run all 31 actual test cases; preserve their exact assertion identity and source population. Candidate links are marked NOT_LIFECYCLE_ADMITTED.

**Limits:** Case IDs are authored identities, not proof receipts. These tests do not establish full component obligation satisfaction, rendered keyboard behavior, independent accessibility assessment, Shared package approval, registered observers/oracles/providers, native Lifecycle admission or phase closure. No component or obligation is added by this case catalog.

## PXD-058 — Immutable caption registration and exact read definitions

**Decision:** Accept the bounded definition semantics of the existing caption-version-write and caption-version-read operations and caption-version identity. No operation, family or obligation is added. Registration appends one immutable version and authoritative receipt with exact tenant/source/version, typed parent, source clock, ordered segment content, language disposition and current governing authority. A legacy transcription UUID or untyped fixture parent does not establish canonical transcript-version identity. Structural safe-integer ticks preserve declared source-clock units; they do not establish scientific alignment accuracy.

**Request and recovery:** Select an explicitly versioned fixed-tuple compact JSON/UTF-8 SHA-256 fingerprint recipe, retaining exact validated content, optional-field presence and ordered segment tuples before dispatch. The key remains tenant/principal/request scoped. Identical replay returns the original receipt; mismatching content conflicts. Unknown registration first reconciles the same request and full fingerprint. Absent, expired or unavailable evidence never proves no effect. Only an authoritative durable terminal no-effect receipt excluding in-flight/future commit may permit an explicit same-key retry after fresh policy. The existing read has exclusive EXACT_PAIR and REGISTRATION_REQUEST selectors; request reconciliation returns the original immutable version/receipt, not a later version. Pair mismatch discloses incompatibility without rescaling or choosing a winner.

**Sources and acceptance:** `pdp-1-domain-data/operations.yaml`, `domain-objects.yaml`, `action-contracts.yaml`; `scripts/lib/media-caption-version-definition-validation.mjs`; the two principal executable cases in `tests/media-caption-version-operation-definitions.test.mjs`. Their authored case identities provide partial source-definition evidence for two existing obligations only.

**Limits:** Registration is not review approval, provenance export, delivery, publication or rights clearance. Fixture flags, repeated simulation saves and legacy IDs are observations, not canonical idempotency/authority. Deployed identity, policy/storage providers, transport methods, security/scientific/independent review and native Lifecycle acceptance remain unqualified. No runtime implementation is authorized.

## PXD-059 — Caption registration and comparison interface grammar

**Decision:** Accept exact write fields/results/errors, trusted host fields, typed parent and source-clock guards, full request fingerprint and the two exclusive read selectors. Same-request unknown-outcome reconciliation precedes mutation replay. Pair reads do not approve content, merge versions or grant rights. Registration confirmation and its durable finality are distinct from transport acknowledgment.

**Sources and acceptance:** `pdp-2-design-interface-system/action-finality-grammar.yaml#boundedCaptionVersionSlice`, checked against PXD-058 contracts and J03-7/J03-8 under PXD-060; `tests/media-caption-version-interface-grammar.test.mjs`.

**Limits:** Web action dispatch and synthetic fixture CLI are observed source identities only. No current HTTP, SDK, gRPC, Agent Tool or event equivalence is invented. Scientific accuracy, current policy/provider qualification, independent interface review and native phase acceptance remain separate.

## PXD-060 — J-03 registration/comparison experience and capability correction

**Decision:** Accept the exact definitions for the existing J03-7 registration and J03-8 comparison steps. Preserve the first six steps, selected audio scope and all global populations. Registration is irreversible within this operation and confirmed only by its authoritative receipt; comparison retains unknown reversibility and is not projected as a public undo boolean. Runtime verification remains not run; actual source contract checks are recorded separately.

**Capability correction:** The save action claims output registration only. Its required internal provenance metadata is not provenance export. Propagate the central action crosswalk to each affected screen reference without accepting unrelated screen behavior. The provenance-export capability itself is not retired or accepted by this correction.

**Sources and acceptance:** J-03 journey, action registry, correct-captions/compare-caption-versions screens and the additional edit-captions crosslink, experience source bindings and the recomputed journey registry; `tests/media-caption-version-experience-definitions.test.mjs`. Public effect/finality projection is restricted to the exact write action, source PXD-058 and grammar PXD-059.

**Limits:** No new journey, step, action, operation, transition or runtime behavior is added. Caption creation/comparison is not an invented state transition; canonical scientific quality, full J-03 video scope, independent experience review and native Lifecycle acceptance remain open.

## PXD-061 — Bounded caption capability bindings and source-case evidence

**Decision:** Accept the two existing leaves' captionVersionDefinitionSlice mappings: output registration to J03-7 and caption inspection/comparison to J03-8. Preserve the earlier J-02 inspection definition separately. These mappings establish only the selected caption-domain definitions, not generic artifact wire version identity, content availability or complete leaf coverage.

**Sources and acceptance:** `pdp-0-product-truth/capability-leaf-review.yaml` selected caption slices; PXD-058 canonical records and PXD-060 selected steps. Retain two authored case IDs for the existing caption operation obligations, exact principal test identities, positive contract checks and negative scope/identity/admission checks. Source links remain NOT_LIFECYCLE_ADMITTED.

**Limits:** All 462 leaves, 383 unresolved applicability targets and 445 unbounded leaves remain in the original population. No new capability or Lifecycle obligation is added. Source/parent/receipt integrity and mismatch disclosure are definition criteria; scientific quality, execution location, resource and reproducibility qualification remain open. Internal provenance does not imply export, approval or publication. Generic artifact identity, runtime and independent/native acceptance remain unclaimed.

## Governance decisions for this authority root

### GOV-AUTH-001 — Use authored partial relations for traceability

- **Status:** selected governance representation; not a product-semantic
  acceptance.
- **Decision:** [`traceability.yaml`](./traceability.yaml) records authored
  task/artifact relations and selected cross-artifact links. Relationship
  truth remains in the owning Phase 0 records; the map does not copy those
  records or assert complete closure.
- **Limit:** P0-010 must independently inspect reference closure and semantic
  completeness after the remaining Phase 0 owner reviews.

### GOV-AUTH-002 — Store acceptance inputs, not computed phase results

- **Status:** selected governance representation; not an acceptance result.
- **Decision:** [`acceptance.yaml`](./acceptance.yaml) stores explicit human
  decision inputs, required owner review, and evidence needs. It contains no
  generated closure/currentness result.
- **Limit:** The Tools-owned schema/validator binding remains open under
  `GAP-MEDIA-TOOLS-SCHEMA-BINDING`; Lifecycle-owned generated observations
  remain open under `GAP-MEDIA-CURRENTNESS-COVERAGE-GENERATION`.

### GOV-AUTH-003 — Do not hand-maintain currentness

- **Status:** required by the master plan; generation path unresolved.
- **Decision:** No `currentness.yaml` is created until the owner-approved Lifecycle
  binding can generate a reproducible observation. This repository does not
  introduce a generic closure engine or manually assert that artifacts are
  current.

## Product proposals awaiting acceptance

P0-002 through P0-009 have authored material, but those records remain
proposals or work in progress until their listed human and external-owner
reviews are recorded. In particular, P0-007 profile, fallback, quality,
calibration, and optimization semantics do not qualify an engine, model,
provider, metric, or measured output. Their required specialist decisions are
listed in the owning files and in [`acceptance.yaml`](./acceptance.yaml).

P0-010 independent semantic acceptance remains pending. Phase 1, Phase 2, and
Phase 3 are not accepted and remain gated by the dependencies in the master
plan. No entry in this log changes the migration source-of-truth or gap
register; see [`source-manifest.yaml`](./source-manifest.yaml) and
[`gaps.yaml`](./gaps.yaml).

### PXD-062 — Canonical transcript-version identity and exact inspection

- Authority: Media product semantic owner under the user's delegated authority; definition only.
- Decision: Accept the necessary `media.domain.transcript-version` identity and the existing `media.operation.transcript-version-read` exact-version query. Trusted tenant/principal and current scoped read authority govern both the immutable version and linked source. Legacy transcription UUID, job ID, provider result artifact ID and text digest are not interchangeable selectors.
- Sources: PDP-0 `journey-catalog.yaml#J-03`, `capabilities.yaml` transcription uncertainty/source-version constraints; PDP-1 `domain-objects.yaml#media.domain.transcription`, the existing transcript read contract and caption registration's typed canonical-parent requirement; typed SDK/gRPC and persistence records remain source observations.
- Rationale/alternative: Retain the legacy record's actual identity while adding one required canonical version identity. Treating a legacy UUID or fixture parent as canonical would falsely satisfy caption lineage. This is a prerequisite of the existing journey and caption contract, not a new operation or optional feature. One necessary domain-object obligation is added; acceptance tests and source proof route accompany it.
- Boundaries: Immutable content/source identity, supplied evidence and original provider units remain intact. Missing timing permits inspection. Separately identified qualified source-clock mapping is read-context evidence, not mutation or scientific quality. Caption-parent use additionally requires authoritative clock, rate, duration and source match plus current registration authority. Visibility does not grant that authority. No producer, model, transport, security qualification, independent signoff or native Lifecycle receipt is admitted.

### PXD-063 — Transcript inspection interface grammar

- Decision: Accept only `boundedTranscriptReviewSlice` for the existing exact-version read, action and J03-4, sourced from PXD-062. Required/conditional fields retain explicit availability, source identity, uncertainty and clock mapping evidence. No omitted observation becomes zero, certainty or correctness.
- Sources: PDP-2 `action-finality-grammar.yaml#boundedTranscriptReviewSlice`, PDP-1 exact transcript read/object definition, existing UI and synthetic CLI observations.
- Boundaries: Query-only cancellation means stop waiting; later reads recheck authority. Scope-safe missing/inaccessible responses do not reveal global existence. No HTTP/SDK/gRPC/Agent/event equivalence, production CLI availability, public reversibility boolean, registration or approval is inferred.

### PXD-064 — Existing J03-4 transcript review experience

- Decision: Accept the bounded source definitions of the existing `review-transcript` step, screen and action, linked exactly to PXD-062/PXD-063. Bind actor, immutable object, current authority, success, failure, recovery and query transition applicability. Preserve the other seven ordered steps and all original journey/action populations.
- Sources: PDP-3 `journey-contracts/transcribe-and-correct-captions.yaml`, `screen-contracts/review-transcript.yaml`, `action-registry.yaml`, `experience-source-bindings.yaml` and the original J03 intent.
- Boundaries: Inspection exposes unverified supplied content and missing evidence; it cannot approve, correct, register or publish. No domain mutation transition is invented. Read reversibility remains UNKNOWN with no public effect/finality boolean. Actual runtime verification remains not-run with no actual evidence; source definition checks are recorded separately. Independent experience/accessibility and native acceptance remain open.

### PXD-065 — Transcript inspection capability and source proof scope

- Decision: Accept only the transcript inspection slice of existing `media.artifact.inspect`, preserving its J02 metadata and J03 caption comparison definitions. Author actual partial source cases for the necessary canonical object and existing read requirement. No new capability, journey, step, action or operation family is introduced.
- Sources: `capability-leaf-review.yaml#media.artifact.inspect.transcriptVersionDefinitionSlice`, PXD-062/PXD-064 and the exact source assertion declarations.
- Boundaries: Full leaf acceptance, scientific quality and current runtime availability remain unclaimed. The 462 leaves, 383 unresolved targets and 445 unbounded leaves retain their denominator/status. Case IDs/source links do not admit providers, observers, oracles or native phase receipts. PXD-026 through PXD-039 retain their original approved scopes.

### PXD-066 — Existing caption draft operation and local snapshot

- Authority: Media semantic owner under delegated user authority; definitions only.
- Decision: Accept the existing `media.operation.caption-draft-write` for its two existing text-correction and manual timing actions. Define a nested session-local draft value and host preparation recipe, not a new canonical persisted object or remote operation. Trusted active-session ownership, exact immutable source/typed parent and expected local revision govern each atomic edit.
- Sources: Existing J03 steps5/6, PDP-1 draft operation, canonical transcript/caption parent contracts, and source-observed simulation draft/reducer/CLI/provider correction shapes. Observations are not runtime equivalence.
- Required boundaries: Faithful supplied parent segments with stable identities or explicit user-authored preparation; otherwise block initialization. No implicit segmentation, joining, IDs, language, speaker, confidence, clock or provider-unit conversion. Text edits may preserve missing timing; manual tick edits require explicit user values and qualified exact-source clock/rate/duration. Complete validation/policy failure preserves the old snapshot.
- Revision/recovery: Edits and guarded undo advance monotonic safe-integer revisions. Exhaustion rejects atomically. Undo requires same session, identity, source/parent lineage, exact current revision and retained prior snapshot; never resets a revision or causes ABA. Rebase creates a distinct new draftId/revision0 under fresh policy; retain the stale draft until explicit discard. Discard/cancellation cannot delete immutable parents or reverse registration. Registration uses its separate contract and fresh authority; no durability, provider or native admission is claimed.

### PXD-067 — Caption draft interface grammar

- Decision: Accept only `boundedCaptionDraftSlice`, exactly linked to PXD-066 and the two existing actions. Preserve separate TEXT_CORRECTION and TIMING_ALIGNMENT field sets, full local snapshot/timing union, explicit initialization, CAS, exhaustion, guarded undo and new-identity rebase rules.
- Sources: PDP-2 action/finality grammar and exact PDP-1 draft definition; existing UI/fixture CLI/provider shapes remain separately observed.
- Boundaries: User tick edits are manual observations, not qualified forced alignment. Local conditional undo cannot become an unconditional public reversibility boolean or remote-effect reversal. No HTTP/SDK/gRPC/Agent/event equivalence, durable storage, scientific alignment, license or runtime availability is admitted.

### PXD-068 — Existing J03 correction and manual timing steps

- Decision: Accept bounded definitions for J03-5 and J03-6, existing correction/timing actions and their selected screen consequences, linked exactly to PXD-066/PXD-067. Both prepare/use a session-local draft; source and typed parent stay immutable. Bind actor, object, authority, success, failure, recovery, initialization and explicit local-only transition applicability.
- Sources: Existing journey, action registry, source bindings, `correct-captions` and `edit-captions` contracts. Preserve the other six steps, transcript inspection, caption registration/comparison and all original populations.
- Boundaries: LOCAL_DRAFT_UPDATE/CONDITIONAL undo cannot project unconditional public effect/finality booleans. No canonical domain state edge is invented for a local value. Actual runtime verification remains not-run and evidence empty; separate source checks do not establish runtime behavior or independent experience/accessibility acceptance.

### PXD-069 — Manual timing capability crosswalk and source case

- Decision: Accept only the bounded draft slice of existing `media.artifact.derive`; narrow the manual timing action, its existing step and affected screen consequences to that capability. Reject `media.speech.transcription.forced-align` as the meaning of manual user-entered tick edits. Its source requires an authorized audio/transcript operation and qualified profile producing timing observations with uncertainty.
- Sources: Exact `capabilities.yaml#media.speech.transcription.forced-align` and draft/J03 action definitions. Preserve forced alignment as original normative scope and preserve its historical broad J03 applicability trace explicitly as context only. Current exact action/operation bindings are empty/unresolved; no algorithm or optional operation is added.
- Counts/acceptance: The broad inventory classification remains 462 leaves/383 unresolved/77 journey traces/445 unbounded/full accepted0; journey traces are not exact accepted operation behavior. One actual partial source case links the existing draft operation obligation. No new capability, domain object, journey, action, operation family or proof obligation. No provider/observer/oracle admission or native receipt is fabricated; PXD-026 through PXD-039 retain their approved scope.

### PXD-070 — Existing audio transcription request acceptance

- Authority: Delegated Media semantic owner; definitions only.
- Decision: Define the existing transcription-submission operation for one exact immutable audio source, explicit language intent and selected profile identity/version/configuration, current scoped processing authority and declared purpose/retention/location. Atomic logical-request and receipt registration precedes any asynchronous provider dispatch. Acknowledgment identifies the original logical job and receipt; it does not assert QUEUED/RUNNING, completed recognition, transcript accuracy or review approval.
- Sources: Existing request-transcription action, J03-2, canonical source/version/policy contracts, file-transcription capability and observed HTTP/SDK/CLI/gRPC implementation shapes. The broader transcription, job-state/attempt, streaming and provider-correction families retain their separate unresolved scope.
- Recovery decision: Trusted host prepares and retains the complete immutable request snapshot/fingerprint before dispatch. Exact scoped request identity and canonical fingerprint govern replay/conflict; ambiguous, absent, expired or incomplete evidence stays UNKNOWN. Reconciliation is a receipt read with current scoped read authority, distinct from permission to process or replay. Revoked processing authority cannot authorize another dispatch and does not by itself deny a separately authorized receipt read. Conflict preserves the original request; refusal of a different payload does not prove the old key had no effect.
- Alternatives rejected: Inferring language/profile support from a fixture; treating a synchronous recognition RPC as acknowledgment parity; replaying a partial snapshot/new key after timeout; conflating submission acceptance with a job-state transition or calibrated scientific quality.
- Boundaries: No transport, production provider, license/security/scientific qualification, independent assessment or native Lifecycle admission is claimed. PXD-026 through PXD-039 retain their original scopes.

### PXD-071 — Transcription submission interface grammar

- Decision: Bind only the existing action and exact PXD-070 request-acceptance/read-reconciliation branches. Preserve immutable request/profile/language fields, current branch-specific authority, full fingerprint preparation, original receipt identity, typed rejection/conflict/unknown outcomes and deliberate recovery.
- Sources: The bounded transcription-submission grammar and exact PDP-1 operation; fixture channels and recognition RPCs remain observations.
- Boundaries: Canceling a wait/request is not reversal or confirmed provider stop. An acceptance receipt is not recognition completion. No Boolean effect/finality coercion, full cross-interface parity, scientific outcome or runtime admission is accepted.

### PXD-072 — Existing J03 transcription submission step

- Decision: Bind J03-2 and request-transcription to PXD-070/PXD-071 for the selected audio lane. Preserve exact source identity, explicit request/profile/language intent, current authority, retained pre-dispatch snapshot, stable job/receipt acknowledgment, failure distinctions and same-key receipt recovery. Receipt reconciliation and another processing attempt require their distinct current authority checks.
- Sources: Existing J03 contract/action/source bindings and transcription-progress screen consequence. J03-1 source selection and J03-3 job-state observation remain separate unresolved definitions; steps4–8 retain their approved bounded definitions.
- Boundaries: REQUEST_ACCEPTANCE with UNKNOWN reversibility cannot become an unconditional public effect/finality Boolean. Receipt registration is not an accepted canonical job-state edge. Actual runtime checks remain not-run with no evidence; source assertions do not establish independent complete-experience acceptance.

### PXD-073 — Existing capability acceptance slice and source case

- Decision: Bound only the request-acceptance slice of the existing job.submit and speech.transcription.file leaves to J03-2 and the existing submission operation. Preserve the full capability meanings and their unresolved recognition/execution, profile, license and quality qualification; acknowledgment alone cannot satisfy either whole leaf.
- Sources: Original capability identities, PXD-070/PXD-072 and actual source assertion declarations for the existing submission obligation.
- Population boundary: No new capability, operation, domain object, action, journey, step or proof obligation. Existing 462-leaf and 348-obligation denominators remain unchanged. Actual source cases are partial source checks, not registered observer/oracle/provider bindings, native receipts or phase closure.

### PXD-074 — Exact temporal/spatial definition conversion profiles

- Authority: Explicit user-delegated Media semantic ownership for PDP-0 through PDP-3, October 8, 2026; definition decision only.
- Decision: Select rational seconds-per-tick with signed-64-bit ticks and explicit identified media/simulation/story clock and stream; exact BigInt intermediates; caller-selected exact/floor/ceil/ties-even conversion; destination overflow rejection and signed rational loss. Select half-open audio sample boundaries with explicit rate/count; exact image-version pixel boundaries with top-left/right-down axes and rational normalized coordinates; exact SI decimal length/time scalar conversion with dimension checks.
- Sources: PDP-1 `value-objects.yaml#canonicalConversionDefinitions` and `interoperability.yaml#canonicalDefinitionConversionBinding`; existing PDP-0 `time-units-fidelity.yaml`; executable definition oracle `scripts/lib/media-temporal-spatial-definition-model.mjs` and `tests/media-temporal-spatial-definition-model.test.mjs`.
- Review: Eight executable definition tests cover exact signed-64-bit/unsigned rate/dimension boundaries, invalid unit names, rational 30000/1001 cadence, thousand-year exact round trip, signed rounding loss/ties, destination overflow, unknown/cross clocks, sample bounds, stale image version/dimensions, coordinate convention, exact SI ratios and dimension-denial. Existing unspecified wire units are unchanged. The selected profile denies implicit alignment, encoder priming/padding, float fps equivalence, crop/rotation/world frames and arbitrary unit conversion.
- Boundaries: This retires the typed conversion/loss-oracle portion of P1-09 for these explicit definition profiles. Full per-interface interchange parity, qualified scientific/domain expert review, decoder/provider timing accuracy, clock calibration, runtime implementation and native Lifecycle proof remain open. No legacy scalar field is silently assigned a unit or canonical identity. No original task status or phase receipt is changed.

### PXD-075 — Total action-role classification and source envelopes

- Authority: User-delegated Media definition owner; classification and definition-source fidelity only.
- Decision: Accept the 146-record typed action-role inventory for exact existing action identities. The actor, applicability guard, stated effect, original reversibility value, finality and failure/recovery fields must match the authored action source. Explicit canonical operation references must resolve; ordered workflows preserve their operation order. Local selection/session-draft roles are limited to the existing declared local effect. Read-only observation with an unresolved query binding stays unresolved. Consequential actions without an exact operation remain unbound and cannot authorize effects. Shared identity handoffs remain external owner contracts.
- Sources: PDP-3 `action-registry.yaml#actions[].actionDefinitionSemantics.typedDefinition`, PDP-1 `operations.yaml#actionOperationDispositionInventory`, and `tests/pdp-experience-action-inventory.test.mjs`.
- Review boundary: The finite 146-record coverage and exact field crosswalk are useful integrity criteria; copying source prose does not complete canonical object/operation, guard evaluation, full recovery behavior, journey allocation, component prop contracts or any original P3 Done clause. New precise canonical definitions remain separately reviewed at their owning PDP-1 sources.
- Projection rule: Reject missing/mismatched identity, unreviewed decision, unsupported role, stale envelope or unresolved operation reference. No conditional/unknown reversibility becomes a public boolean. Typed provenance is not runtime admission or independent acceptance; all records retain NOT_ADMITTED. Do not clear the action/effect/journey projection blocker solely because this inventory is total.
- Exclusions: Qualified behavior, semantic equivalence across channels, independent visual/accessibility/domain review, provider admission, original task completion, native receipts and phase closure.

### PXD-076 — Central design grammar and pinned Shared dependency evidence

- Authority: User-delegated Media product/design owner under the 38-task PDP mandate; requirements and bounded source evidence only.
- Decision: Accept the central interface identity/authority/error/unknown/retry/cancellation grammar in `pdp-2-design-interface-system/interface-grammar.yaml`, plus the explicit density, reading-order, responsive context preservation and accessibility requirements in their owning PDP-2 files. Preserve all 47 existing template/layout selections; legitimate central pattern compatibility must resolve each applicable composition. A selection does not admit a rendered instance.
- Review: The Shared public reduced-motion defect was corrected at its Shared source owner, without changing Media's CSP. Shared main `c6d182af472c8954438f219c08d0202d1faa63a3` is a clean pinned development snapshot; nine isolated packed public artifacts and nine light/dark semantic alias paths pass consumer checks. Four Shared control tests and a Chromium computed-style check establish zero decorative transition duration for the four affected controls under reduced motion. Exact evidence is in `docs/implementation/verification/pdp-38/shared-artifact-consumer.txt` and `shared-control-motion.json`.
- Boundary: Pinned development consumption is permitted by P2-02's direct criterion; release publication is a separate excluded objective. Package manifest license metadata is not legal approval. The unconsumed ui-styles recipe candidate remains excluded with its unresolved bridge recorded. No Shared publisher/owner acceptance, full composed forced-color/keyboard conformance, independent human visual/AT review, component-family equivalence, comprehension approval or Lifecycle receipt is established by these source checks. The two canonical design gates remain pending.

### PXD-078 — Bounded public effect and finality taxonomy mapping

- Authority: Explicit user-delegated Media semantic/design ownership under the 38-task PDP mandate; definition mapping only.
- Decision: Authorize the exact per-action taxonomy candidates for the 144 existing Media actions in `public-effect-finality-taxonomy.yaml`, excluding the two externally owned Shared identity handoffs and the newly authored reconnect action. Local selection/session-draft effects map to local state change with the committed-source preservation boundary retained. Canonically bound commands, queries and ordered workflows map to an external call boundary; this does not assert domain mutation, successful execution, or operation completion. Ordered workflows preserve their operation order.
- Review: Exact action identities, original effect/finality/reversibility declarations, canonical operation identities and COMMAND/QUERY kinds are crosschecked by `tests/pdp-experience-public-taxonomy.test.mjs`. The mapping describes the authored definition, including unresolved truth. Conditional and unknown reversibility, and unresolved confirmation, must be emitted as their enum dispositions without Boolean coercion. Three historical reviewed public records preserve their original IDs and review chains.
- Projection conditions: Require this decision's exact bounded review marker, matching source envelopes, exact canonical operation references/kinds and supported taxonomy dispositions. Deny stale source values, forged review/admission markers, unresolved Shared roles, unsupported roles, and attempts to treat a read-only query as state mutation. The new reconnect action needs its separate source-specific review before projection. Current Tools source supports the enum contract; an older installed snapshot does not establish that support or public package publication.
- Boundaries: This approves candidate taxonomy mapping only. It does not establish guard truth, full action/journey behavior, component prop reachability, recovery correctness, runtime admission, whole P3 task completion, qualified independent acceptance or a Lifecycle phase receipt. Tools package-owner review and Shared contract binding remain separately evidenced dependencies.

### PXD-079 — Explicit pixel-center control convention

- Authority: User-delegated Media semantic owner; exact definition conversion only.
- Decision: Preserve the distinct pixel-boundary profile from PXD-074 and add `media.value.image-pixel-center` in canonical PDP-1 value objects. A zero-based rational center index names the first center at zero and last at dimension minus one. Its normalized mapping is `(index+1/2)/dimension` for the exact image version and dimensions; a one-pixel axis maps to one half. Top-left origin and right/down axes are explicit.
- Review: The executable definition oracle tests first/last and subpixel center round trips, the one-pixel case, maximum supported dimensions, exact half-pixel offsets, out-of-extent/border rejection, stale version/dimensions, incorrect axes and mutual center/boundary convention rejection. Nine temporal/spatial definition tests now cover the five selected profiles.
- Boundary: This closes the center-coordinate declaration/mapping meaning of MPSEM-0261-C005/C006 at its canonical source. It does not assign a convention to legacy wire coordinates, introduce implicit image transforms, establish camera/world-frame calibration or qualify vision/runtime/scientific behavior. Independent domain acceptance remains pending.

### PXD-080 — Canonical descriptor, source-time and fidelity requirements

- Authority: User-delegated Media definition ownership; canonical meanings reside in PDP-1 `value-objects.yaml#ownerDescriptorDefinitions`. PDP-0 `time-units-fidelity.yaml#ownerDescriptorDefinitionHandoff` references that authority while preserving historical proposal and runtime observations.
- Decision: Define six named contracts for image/video metadata, audio metadata, exact source frame/sample mapping, resolved visual geometry, simulation/domain fidelity and replay provenance. Technical metadata declares every slot as typed KNOWN, UNKNOWN or explicitly non-applicable; unknown slots cannot satisfy a profile's required known metadata. Image/color/alpha and audio mastering requirements remain independent from provider defaults. Immutable version references and exact color/LUT fingerprints bind the corresponding definitions.
- Timing/geometry decision: VFR maps retain exact original stream/clock/version PTS, DTS and duration ticks, including declared discontinuities; neither last-frame PTS nor total recording duration is guessed from a rounded fps. Changed-rate/normalized output requires a new artifact and explicit loss/provenance. Preserve 24000/1001 source cadence, explicit priming/padding, sample-rate conversion and drift mapping; unsupported drop-frame adapters remain unsupported. Display aspect, model dimensions and final crop/pad/scale are distinct. Exact display-aspect checking includes pixel aspect and rejects guessed preservation or unknown change authority.
- Fidelity decision: Canonical model/solver inputs explicitly name model/equations, initial/boundary conditions, solver/step/tolerances/integration, collision/mass/inertia/material and sampling contracts. Scene meshes are independent from collision representations; pivots and coordinate/unit transforms remain explicit. Domain-owner tier mapping and scientific fidelity cannot be replaced by photorealistic rendering or lowered by visual LOD. Replay claims require their exact class, predicate, metrics/tolerances, scope and source/output/execution provenance; unqualified evidence cannot support a replay claim.
- Verification: Five descriptor definition tests compile every declared JSON schema and exercise mandatory-slot omission, untyped/overflow/unknown-value denial, profile completeness, exact VFR/discontinuity mapping, display/pixel aspect, unauthorized aspect changes and fidelity/provenance boundaries. Nine existing conversion tests continue passing. These are definition oracles and structural contract checks; supplied metadata/evidence truth is not inferred.
- Boundary: No decoder capture, alpha/color round trip, encoder timing, mastering compliance, solver validity, domain-owner tier acceptance, qualified scientific review, actual replay, runtime eligibility/admission, whole P1-09 completion or Lifecycle proof is asserted. Legacy unspecified wire fields retain their explicit adapter gaps. A declared authority reference still requires the real authority's current verification before an effect.

### PXD-077 — Explicit same-session reconnect request definition

- Authority: User-delegated Media product/experience semantic ownership; bounded definition and candidate mapping only.
- Decision: Accept the additive `media.action.request-live-session-reconnect` as an explicit user request for a fenced transport/lease handshake on the same tenant-scoped existing DEGRADED live session. Its exact operation is `media.operation.capability.media-stream-session-reconnect`. Trusted tenant/principal/delegation come from the host, and the request fingerprint is server-computed; neither is accepted as caller body authority. Exact input1/input2/requestId wire fields bind the canonical PDP-1 request schema.
- Guard definitions: Match session/tenant/owner, current purpose-scoped consent and lease/fence, authoritative prior-frame outcomes, and exact safe next sequence. Missing, invalid, unknown, conflicting or mismatched evidence holds. Acknowledged frames ahead of the supplied fence are contradictory; a rejected next frame does not advance acknowledgment. The same-session recovery budget has an exact policy identity, current/exhausted/expired/unknown disposition, safe positive remaining allowance and future deadline relative to its owner observation; missing, expired or exhausted budget holds. Supplied definition facts are not real authority observations or a fresh dispatch-time check.
- Finality/recovery: A current session-owner receipt binds request identity/fingerprint, session, lease version and resolved frame outcome references. Transport/request acknowledgment does not assert CONNECTED, restored session, transmitted frame, completed processing or recalled prior disclosure. UNKNOWN remains unresolved and reconciles the same request; no blind replay, replacement session, automatic frame drain or new-key retry. Reversibility stays UNKNOWN and explicit user confirmation REQUIRED.
- Verification: Primary review checked canonical request/receipt and authority references, corrected trusted-context separation, rejected contradictory frame evidence, and added the previously missing budget guard. The coordinator repeated seven taxonomy/mapping tests and all 45 simulation tests successfully. These assert bounded definition consistency and fail-closed branches, not an actual reconnect.
- Projection: Authorize an exact public external-call candidate with UNKNOWN reversibility/undoability and REQUIRED confirmation, source-bound to this decision and the authored action envelope. No Boolean coercion, arbitrary decision substitution or widening of PXD-078's 144 original action scope is permitted. The two Shared identity handoffs remain separately unmapped.
- Boundary: The definition oracle always returns dispatchAllowed false and does not consume a budget, acquire a lease, verify actual consent freshness, send a frame or contact a provider. No whole P3 task completion, qualified behavior/independent phase acceptance, runtime admission or native Lifecycle receipt is established.

### PXD-082 — Requested Media identity adapter boundary

- Authority: User-delegated Media product definition ownership. Shared retains authentication, identity, membership, delegation and authorization authority.
- Decision: Approve Media's requested adapter-normalized context contract at `pdp-3-product-experience/handoff-bindings.yaml#handoffs.media.handoff.identity.mediaOwnerDefinition`. Anonymous first-use initiation and authenticated explicit workspace selection are separate. Only allowlisted continuation references, opaque user-selected workspace references and non-secret correlation data cross the Media request boundary; caller credentials, content and authority claims are rejected. The host establishes the interaction nonce and identity context out of band.
- Review: The coordinator repeated five identity definition tests after correcting initial anonymous access, all-outcome owner verification, exact immutable owner pin, nonce/route/workspace and principal/tenant binding, selection evidence, canonical UTC timestamps and freshness. Missing, malformed, contradictory, foreign, expired or unverified facts hold rather than establishing a context. Denial and revocation responses cannot bypass these checks. Invalid options and injected or inherited fields fail closed.
- Boundary: These are proposed Media adapter fields, not existing Shared wire names or signature verification. The pure evaluator accepts supplied definition facts only; its acceptable disposition does not establish authentication, authorization, actual fresh authority, live adapter behavior or runtime admission. The two public Shared action mappings remain withheld until the exact owner contract and consumable artifact are provided under Shared issue 242. No independent acceptance, whole task completion or Lifecycle phase receipt is issued.

### PXD-083 — Formal Media component prop definitions for candidate projection

- Authority: User-delegated Media definition ownership; applies to the 28 contract-only families in `pdp-2-design-interface-system/component-contracts.yaml`. Preserve the three existing public-source family dispositions.
- Decision: Permit candidate required-prop mapping from these exact formal definitions and `component-value-types.yaml`. Resolve every named value schema and canonical view, registered route, action and intent reference. Preserve closed shapes, exact tenant/version tuples, declared state/variant pairs and family-specific invariants. Temporal values use bounded decimal representations and the canonical PDP-1 conversion oracle; half-open intervals require exact same-clock ordering.
- Review: The coordinator corrected nonexistent route references, self-asserted identity readiness, unbounded time representations and invalid consent examples. Context-ready requires the separately supplied host-created request, immutable expected owner pin, current time and registered-route policy; supplied component metadata cannot create trusted authority. The coordinator repeated the component/composition suite: 13/13 passed, including adverse fields, same-process mutation isolation and a changed-source cache-freshness case.
- Reviewed cut: Component contracts SHA256 `5d5eb8711b84b2666b1a593a00e62c4ec935966d6f9e4f65f19385aade6ea290`; value types `2a9d0209151c6c1879906dbdfccd6cdf265ee06de4c7c700a773150cada417ef`; validator `7197f7b6cd0ebf6a4e774ca66466702fa6eaa2b3e2108702f3a82b27699b6d90`; component tests `dff0b9b84f349dd078a593a77e6d16a2267387a521b5f23b25ccbbca70aeee7e`. A later source change requires explicit impact review or retest.
- Boundary: Approval covers formal source prop/type projection only. It does not bind a Shared export for these families, implement or admit a renderer, verify supplied observation truth, establish assistive-technology/visual conformance, complete a whole PDP task, replace independent acceptance or issue Lifecycle evidence.

### PXD-084 — Record the bounded migration owner-source semantic review

- **Authority:** user-delegated Media semantic definition ownership; coordinator source review.
- **Approved scope:** exactly 81 claim-specific owner-source routes recorded in `docs/implementation/verification/pdp-38/migration-coordinator-review.json`. The record set preserves exact claim IDs, source text hashes, target references and reviewed value hashes. This review follows corrections to import authority, estimated versus ground-truth results, model acquisition and fallback, quantity conversions, route continuity, package compatibility and public dependency ownership.
- **Historical scope:** `MPSEM-0160-C001` is an execution-scope supersession under the current 38-task mandate. The historical Explorer requirement remains program truth; scope supersession does not establish semantic parity.
- **Excludes:** all unreviewed migration fragments, whole-task source completion, qualified independent acceptance, publisher or legal authority, runtime admission and Lifecycle phase receipts. Later source changes require a new bounded review of their material impact.
### PXD-081 — Exact capability applicability for the four original business measures

- **Authority:** user-delegated Media semantic definition ownership; coordinator source review.
- **Approved scope:** 1,848 normative exact leaf-by-measure dispositions for 462 capabilities, with 462 nonnormative projection bindings. Preserve the original four PXD-048 measurement definitions. Source candidate counts are 430 output producers, 394 execution-profile operations, 445 potentially asynchronous or uncertain persisted operations and 462 reuse trace leaves. Qualified and admitted measured populations remain unevaluated.
- **Review:** local processing and uncertain execution remain provider candidates; durable writes and all nine recipe commands remain recovery candidates. Recipe specification does not grant agent dispatch but may still have ambiguous persistence. Exclusions use exact operation roles and owner contracts; lack of a background worker, package presence or existing successful outputs cannot narrow the denominator. Bounded query pagination is distinct from a resumable execution identity.
- **Verification:** the coordinator repeated eight measure tests and directly validated all 1,848 live-source pairs. The review caught and corrected 135 discrepancies between normative records and projected reasons/source references before approval. The exact reviewed cut, candidate counts and output digest are in `docs/implementation/verification/pdp-38/measure-source-review.json`.
- **Excludes:** actual measurement, numeric target selection, calibration, provider admission, runtime implementation, whole-task completion, independent acceptance and Lifecycle receipts. Baselines and qualification remain NOT_EVALUATED; targets remain NOT_SET. Later source changes require bounded impact review.
### PXD-085 — Bounded dependency, constitution and qualification migration routes

- **Authority:** user-delegated Media semantic definition ownership; coordinator source review.
- **Approved scope:** exactly 46 additional claim-specific routes in `docs/implementation/verification/pdp-38/migration-policy-source-review.json`, preserving exact source text hashes, target references and reviewed owner values. This cohort is separate from the 81 PXD-084 routes.
- **Review corrections:** retain patent uncertainty in exact license scope; quality and delivery profile identities/versions in cache identity; applicable solver identity/configuration/numerical bounds in reproducibility; all Simple/Guided/Expert controls over the same state/actions; and existing authentication/security/governance reuse through exact reviewed public boundaries. Diagnostic delivery remains distinct from required audit intent; locale fixture requirements do not admit a locale.
- **Verification:** the coordinator repeated the dependency, constitution and qualification cohort suite: 14 tests passed, including missing material clauses, wrong references, stale digests, altered membership and forged acceptance. Reviewed values and the output digest are retained in the exact cohort artifact.
- **Unresolved:** `MPSEM-0166-C004` remains open because the historical OSS inventory file is absent. Public owner-contract adoption, package publication, legal decisions and actual qualification are dependencies, not inferred from the authored clauses.
- **Excludes:** every other migration claim, complete migration parity, whole-task completion, independent phase acceptance, runtime admission and Lifecycle receipts. Later target changes require explicit bounded impact review.

### PXD-086 — Exact profile and cross-product handoff migration meanings

- **Authority:** user-delegated Media definition ownership; coordinator original-claim and owner-source review.
- **Approved scope:** exactly 57 additional normative routes in `docs/implementation/verification/pdp-38/migration-profile-handoff-source-review.json`; none overlap PXD-084 or PXD-085. The single `MPSEM-0469-C001` row label is nonnormative metadata, supported by the original table's first cell; its contract and boundary cells remain separately normative.
- **Corrections:** complete typed artifact input/output requirements; cancellation, retry and reconciliation; local and generic inference ownership; codec/transport/recording/reconnect/latency profile bindings; strict preserve-mode meaning; structured requested/effective profiles; finite canonical command aliases; campaign workflow ownership; and distinct Media, Agent Runtime and Action Plane authority. Similar names, opaque references and generic destination-owner descriptions cannot substitute for these meanings.
- **Verification:** the coordinator repeated all five related suites: 22/22 passed. Earlier incorrect target expectations were replaced with an exact cohort partition, preserving material mutation tests. The artifact retains original claim hashes, exact reviewed target references/values and hashes, and the raw verification-output digest.
- **Excludes:** all remaining migration claims, external-owner contract adoption, legal or scientific authority, independent acceptance, whole-task completion, runtime admission and Lifecycle receipts. Later material target changes require bounded impact review.

### PXD-087 — Bounded state meanings and local request uncertainty

- **Authority:** user-delegated Media semantic definition ownership; coordinator review.
- **Approved scope:** exactly 22 additive machine/dimension state meanings and 18 LOCAL_UNKNOWN predicates in `docs/implementation/verification/pdp-38/state-uncertainty-source-review.json`. Historical state extraction remains intact. QUEUED means no executing attempt; a claimed lease before dispatch does not itself imply execution.
- **Uncertainty:** only an exact current command action/operation/request/fingerprint/local-observation tuple can derive transport uncertainty. FALSE requires NOT_SENT and NOT_WAITED together. A received response remains UNKNOWN until its exact operation result and scope/finality are validated. Query-only rows cannot infer command-effect uncertainty or remote state from query loss. No local transport observation authorizes replay.
- **Review correction:** twelve written predicates initially classified an unvalidated received response as FALSE while the evaluator returned UNKNOWN. Written meanings and evaluator now agree, with exact source-text regression checks.
- **Verification:** coordinator repeat passed all 14 state/observation tests. The artifact retains the reviewed values, source/test fingerprints and raw output digest.
- **Excludes:** other view predicates, actual state/consent/licensor observations, external authority acceptance, dispatch or retry permission, whole-task completion, qualified independent review and Lifecycle receipts.

### PXD-088 — Preserve review serialization and bound one additive policy impact

- **Authority:** user-delegated Media definition ownership; coordinator current-target impact review.
- **Serialization:** PXD-084 hashes UTF-8 `JSON.stringify(value)` for every target, including strings. PXD-085 and PXD-086 hash raw UTF-8 strings and JSON-stringified objects. The 68 apparent PXD-084 string discrepancies are encoding differences; their exact JSON hashes still match the immutable review. Do not rewrite those historical hashes or silently accept either encoding.
- **Approved impact:** only `MPSEM-0388-C003` acquired the additive `hardwareFootprintDoesNotWaiveAdmission` field. Removing that exact field reproduces the original PXD-084 object hash. The new field denies treating hardware fit or local package presence as model acquisition, license, privacy, security, profile or qualification permission; it preserves all prior deny-default acquisition/fallback behavior.
- **Verification:** coordinator repeated the material capability and glossary/domain suites: 16/16 passed. `migration-reviewed-source-impact.json` preserves previous/current hashes and the complete reviewed current value. This is an impact review of an already counted claim, with no additional completion count.
- **Excludes:** actual acquisition or fallback approval, other material source changes, legal or independent acceptance, runtime qualification and Lifecycle receipts.

### PXD-089 — Retire two direct PDP-0 definition criteria

- **Authority:** user-delegated Media product-definition ownership; coordinator full-population source/negative-fixture review.
- **P0-01:** approve the direct definition criterion for all 462 unchanged leaf identities, with exact owner dispositions, typed canonical operation or existing-operation bindings, profiles, bounds and channel applicability. Missing, substituted, duplicated and stale references fail coverage checks. Historical 383-unresolved coverage observations remain historical; task dependencies and phase acceptance are separate.
- **P0-02:** approve the direct definition criterion for 448 closed canonical request/result schemas, 14 exact existing-operation bindings and 170 material payload schemas. Every one of 14 NFRs has a distinct owned measurement definition with exact metric/unit/population/protocol/abstention/evidence and real source references. Six proposed performance surfaces have individual measurement boundaries, initiated-request/error/censored-outcome treatment and an exact percentile method; environments, observations and approvals remain unmet where stated.
- **Verification:** coordinator repeated eight full-population schema/leaf/NFR tests, including required-field omission, overposting/trusted-context injection, unknown/rejected result contradictions, wrong/missing reference and same-count NFR substitution. Existing PXD-081 separately covers the exact four-business-measure applicability population. The current review artifact retains source/test fingerprints and raw output digest; source changes require relevant currentness review.
- **Reporting:** `direct-definition-criteria-review.json` permits only these two current direct-definition predicates to be reported satisfied after their current verification passes. Original full ledger status, dependencies, independent or publisher acceptance and Lifecycle phase currentness remain separate and unpromoted.
- **Excludes:** P0-03 migration parity, other PDP task criteria, actual implementation/availability/qualification, SRE/AT/legal/scientific acceptance, independent phase review and Lifecycle receipts.

### PXD-091 — Approve bounded journey-claim owner routes

- **Authority:** User-delegated Media product-definition ownership; coordinator material-semantic review under the current PDP-0–PDP-3 mandate.
- **Approved scope:** Exactly 24 normative migration claims and one nonnormative REV-12 heading classification in `docs/implementation/verification/pdp-38/migration-coordinator-review-25.json`. The normative claims route to their exact current Media owner definitions; the metadata record proves the complete source row and preserves C002–C004 as separate normative claims. Prior target references and hashes remain in the immutable proposal record.
- **Verification:** The journey semantic suite and coordinator review each passed 4/4 checks. The review checks exact cohort membership, current `JSON.stringify` target pins, the full REV-12 row and its neighboring claim boundaries, and partial cancellation, security, finality and offline cases.
- **Excludes:** Any additional migration claim, migration/task completion, independent specialist or native acceptance, runtime admission, external-owner qualification, and Lifecycle receipt. Source-definition approval does not promote a journey or phase status.

### PXD-092 — Reopen capability criteria after material contract review

- **Authority:** user-delegated Media definition ownership; coordinator material review of published source.
- **Finding:** eleven simulation pass leaves share an output without a pass discriminator and with input-shaped fields; thirty-three simulation crosswalks confuse input SimulationWorld provenance with output; eighteen edit leaves share generic controls/results without exact operation restrictions.
- **Current disposition:** P0-01 and P0-02 require corrective implementation and material reassessment. Preserve PXD-089 and its actual passing tests as history; do not infer satisfaction from unchanged hashes or those tests. P0-04, P1-06 and P2-01 remain separately verified.
- **Required verification:** all affected leaf inputs/outputs reject cross-operation substitutions, absent output identity/provenance and unsafe preservation; source crosswalks name actual outputs. The new source cut must be reviewed before closing this correction.
- **Acceptance boundary:** no original full-task completion, independent phase acceptance, external owner qualification or native Lifecycle receipt is granted.

### PXD-090 — Bounded approval of 112 migration owner-source meanings

- **Authority:** User-delegated Media product-definition ownership; coordinator material-semantic review under the current PDP-0–PDP-3 mandate.
- **Approved scope:** Exactly 109 normative claim routes and 3 nonnormative metadata classifications from the 112-record proposal in `docs/implementation/verification/pdp-38/migration-coordinator-review-112.json`. The normative records preserve complete claim meaning at exact current owner selectors and hashes; the metadata records identify source row labels without product requirements. The immutable proposal artifacts and each claim's previous target references/hashes remain historical evidence.
- **Source impact:** Additive owner rules in goals, domain model and handoff sources are isolated by `migration-goals-owner-source-impact.json`, `migration-domain-model-owner-source-impact.json` and `migration-handoff-owner-source-impact.json`. Removing only each listed addition reproduces the prior reviewed parsed source tree. Existing goal success measures and earlier PXD-084/085/086 cohorts remain unchanged. This approval does not revive superseded execution sequencing from the former 71-task program; historical program truth is retained separately.
- **Verification:** `tests/pdp-migration-coordinator-112-approval.test.mjs`, the goal/domain/glossary/temporal owner-review suites, and the semantic-reconciliation and profile/handoff source-review suites verify exact membership, immutable proposals, source hashes, prior references, the 109/3 partition, current ledger states, source-impact deltas and rejection of unrelated target or acceptance changes. Local focused output was rerun after fixing the source-impact and target-hash encoding assertions.
- **Excludes:** Any other migration claim, task completion, independent specialist acceptance, publisher/legal approval, runtime admission, qualified behavior, or Lifecycle phase receipt. All prior review cohorts and their pins remain immutable; any later source-value changes require a new bounded impact review.

### PXD-093 — Approve the materially corrected capability source criteria

- **Authority:** user-delegated Media definition ownership; coordinator material review after PXD-092.
- **Scope:** current P0-01/P0-02 direct source criteria: 462 leaf identities, 448 effective schemas (419 base and 29 exact overlays), 11 distinct simulation outputs, 18 controlled edits and 33 actual-output crosswalk corrections. Selected profile identity/version, initial-state references, request pass contract, source artifact/version, preservation, MIME modality and provenance are bound exactly. Historical base interfaces are preserved.
- **Verification:** 21 wire/schema/NFR/quality/output tests and 14 leaf/measure tests passed on unchanged cuts; 9 additional current identity/output tests passed after the domain namespace correction. Immutable source and raw-log hashes are recorded in `docs/implementation/verification/pdp-38/corrective-criterion-review.json`. The earlier 15-test corrective observation is preserved separately and does not replace this final review.
- **Limits:** source criteria approval only. Original full-task statuses, dependencies, migration reconciliation, independent/publisher/specialist acceptance, runtime qualification and Lifecycle receipts remain separate. PXD-089 and PXD-092 remain historical; later material edits require review.

### PXD-094 — Approve seven typed observation definitions and their experience labels

- **Authority:** user-delegated Media definition ownership; coordinator material review.
- **Scope:** rights, quality evidence, profile qualification, provenance coverage, declared options, quality recommendation/bounded repair plan and language uncertainty. The five previously unresolved experience labels use exact source-owned query contracts and trusted correlation/subject/authority/read-version/freshness tuples. Nested plan scope, budget/preservation controls, requested kinds and language-specific evidence are validated; unknowns remain explicit. Complete query coverage with no assessments is an observed no-plan result, never readiness.
- **Verification:** 28 source-model tests passed on an unchanged before/after cut, including missing/stale/foreign scope, malformed ready plans, unpaired profiles and explicit negative/unknown observations. Hashes and raw logs are in `docs/implementation/verification/pdp-38/owner-query-current-cut-review.json`.
- **Limits:** no query endpoint, rights grant, provider qualification, action execution, complete 130-step/31-scenario acceptance, qualified independent review or Lifecycle receipt is claimed.

### PXD-095 — Source-only HTTP adapter boundaries and responsive review protocol

The delegated Media definition owner approves the thirteen versioned HTTP adapter source definitions after material correction of their envelope fields, exact payload schema bindings, host context assembly, duplicate request/result identities and explicit outcome mappings. Existing v1 DTOs and handlers remain source-exact observations with explicit non-admission where canonical authority, version, idempotency or finality facts cannot be represented. This decision establishes no route implementation, runtime equivalence or platform qualification.

The four representative responsive source-reference contracts and comprehension rubric are approved as review preparation. Rendered reference conformance and independent visual, comprehension and assistive-technology outcomes remain unevaluated. Nine isolated source tests passed; exact fingerprints and raw output are in `docs/implementation/verification/pdp-38/http-responsive-owner-definition-review.json` and its adjacent log. This bounded decision does not complete an entire PDP task or issue a Lifecycle phase receipt.

### PXD-096 — Reopen direct capability-reference criteria pending exact resolver repair

The coordinator reopens P0-01 and P0-02 direct source approval after identifying dotted operation locators that do not traverse the canonical contract arrays. Earlier source tests stripped the locator prefix and looked up the record ID, so passing those tests did not prove the declared source reference resolved. The implemented payload, output, profile and bounds definitions remain preserved.

Every current capability/leaf-review operation reference and its consumers must use exact array-record selectors and reject unresolved or valid-but-foreign substitutions. PXD-093 remains historical reviewed evidence; its former current correction is preserved in the criterion artifact history. Renewed approval requires material review and verification against the repaired source cut. This correction establishes no independent acceptance or Lifecycle receipt.

### PXD-097 — Approve forty exact experience migration meanings

The delegated Media definition owner approves the forty claim-specific source routes recorded in `docs/implementation/verification/pdp-38/migration-coordinator-experience-review-40.json`. The coordinator reviewed every complete source claim, authored integration rule, positive and negative example, and cited existing PDP-0/PDP-1 authority boundary. These rules preserve proposal-versus-authority, compatibility, source preservation, profile intent, batch and long-running finality, policy-at-effect, tenant isolation, accessible contextual interaction, package qualification and distinct publication semantics. They do not replace the cited domain or policy owners.

The original forty-record candidate remains immutable and pending as historical review input. Current owner rules and the migration ledger carry this bounded source approval; current target and cross-owner value fingerprints are recorded separately. Claim-specific phrase-removal tests reject semantic weakening even when target hashes are refreshed. This decision grants no whole-task completion, independent review, runtime admission, external-owner acceptance or Lifecycle receipt.

### PXD-098 — Review forty-five feature coverage clauses against exact owner contracts

The delegated Media definition owner approves the forty-five bounded review-clause definitions across fifteen feature dimensions recorded in `docs/implementation/verification/pdp-38/feature-review-45-clause-material-review.json`. The coordinator reviewed their complete criteria and exact owner referents, including the corrected ingestion lifecycle distinction, spectral/phase audio measurements and ordered mix controls, video rendering versus encoding, scene and clock identity, spatial coordinate/unit conversion and loss reporting, generation safety and budget, and locale direction and reflow. All 224 declared selectors resolve uniquely; the artifact records each referenced value's fingerprint and the current dimension-clause fingerprints.

The approved clause fingerprints may now be used by the applicability validator. This is bounded definition review, not approval of the whole P0-07 task or the entire applicability matrix. Changes to the reviewed clauses or referent meaning require a new material review. Runtime, browser, assistive-technology, independent specialist and phase acceptance remain pending; this decision grants no authoritative Lifecycle evidence.

### PXD-099 — Accept P0-05 and P0-06 direct definition criteria

User-delegated Media ownership reviewed the exact frozen owner-source cut against both original task-specific criteria. P0-05 now projects the accepted six PDP-1 rules, seven invariants, explicit trust applicability and accountable ownership through the production resolver; incorrect owners, source/trust substitution and unsafe coercions reject. P0-06 now binds all 1,848 capability/measure pairs to their exact operation/profile/bounds authority and preserves honest optional timestamp omission. The frozen combined verification passed 36/36 selected tests, and the actual ProductDefinition generator passed its public validator after adding the required source dependency closure. The reviewed fingerprints and exact output logs are recorded in `docs/implementation/verification/pdp-38/direct-definition-criteria-review.json`. This accepts those direct source criteria only. Original full-task ledger status, dependencies, independent P0-010 review, runtime qualification and Lifecycle-issued receipt/currentness remain separate and unclaimed. P0-07 is not accepted by this decision.

### PXD-100 — Accept the complete 97-claim design migration partition

The coordinator reviewed every exact source clause in the immutable PDP-2 candidate cohort and required material corrections before acceptance: browser/local-worker pairing and origin protection, exact executable/codec build evidence, complete historical Appendix B preservation, protected inspection, photosensitive safe-playback disclosure, scoped replay identity and whole finite CLI registry mappings. The isolated feature/design verification passed 24/24 tests, including material-clause weakening. Ninety-six claims now bind exact owner definition fields. One OpenVDB licensing statement binds preserved historical source text and was checked against the official [OpenVDB license page](https://www.openvdb.org/license/); this records the source fact only and grants no integration or legal clearance. Claim-specific prior/current targets and digests are recorded in `docs/implementation/verification/pdp-38/migration-coordinator-p2-review-97.json`. The live overlay now has 500 parity-verified claim units and 362 remaining locator-only claims, without rewriting historical classifications. Independent migration/design acceptance, Shared publication, actual assistive-technology review, runtime qualification and Lifecycle receipts remain open.

### PXD-101 — Correct four exact references in one reviewed feature-clause referent

The coordinator compared all224 current PXD-098 referents using their original fingerprint protocol. Only the text-to-image capability record changed: its channel-applicability selector now selects its real leaf-adjudication record by ID, and three canonical authority selectors now use the actual slash-separated paths. A recursive material diff found exactly those four reference values; all capability meaning, payload, profile, bounds and availability fields are unchanged. `feature-review-45-clause-reference-correction.json` records the immutable prior/current record hashes and all four exact changes. PXD-098 remains unchanged; only this explicit current referent correction may supplement its validation. This is not a whole-task acceptance, independent review, runtime qualification or Lifecycle receipt.

### PXD-102 — Preserve PXD-097 with an exact additive component-license correction

The coordinator compared the current component-license boundary with the published PXD-097 source. The only addition is the PXD-100 reviewed process-isolation rule; every prior field is unchanged. The addition states that isolation does not waive component or transitive license terms and retains fail-closed unknown rights. `migration-experience-40-cross-owner-correction.json` records the immutable prior/current hashes for the two affected authority dependencies. The 40-claim approval and proposal remain unchanged. No new claim, legal qualification, independent acceptance, runtime admission or Lifecycle receipt is granted.

### PXD-103 — Correct four canonical selectors in two reviewed operation bindings

The coordinator compared all PXD-098 referents against their reviewed records. In addition to the separately approved PXD-101 capability correction, exactly two operation bindings changed: artifact import and file transcription. Each changed only its canonical source-contract and nested wire-schema selector to an actual ID-selected source record. Every other field remains unchanged. `feature-review-operation-reference-correction.json` preserves the four exact prior/current selectors and both record hashes. The original clause approval remains immutable; no whole-task or independent acceptance, runtime qualification or Lifecycle receipt is granted.

### PXD-104 — Reconcile additive component rules without replacing PXD-083

The coordinator compared the current component source to the published PXD-083 reviewed cut. Every prior parsed field and all31 component definitions are unchanged. Twelve behavioral rules reviewed under PXD-100 and their twelve exact normative routing records are additive. `component-current-source-impact.json` records exact prior/current file hashes, unchanged tree hash, all rule fingerprints and falsifiers. The original component review remains immutable. Whole-task acceptance, public implementation beyond existing dispositions, independent review and Lifecycle receipts remain unestablished.

### PXD-105 — Revalidate current P0-05/06 criteria and approve the complete feature/channel source criterion

The coordinator reviewed the current exact source cut after canonical selector corrections and explicit PXD-101/103 supplements. The six accepted domain rules, seven invariants, trust exclusions and accountable owners retain their meanings; the additive erasure contract keeps inventory, hold, tombstone and remote-provider outcomes separate and grants no deployment proof. All1848 measure applicability joins resolve exact capability, operation, profile and bounds sources with honest unmeasured/unevaluated outcomes. The combined P0-05/06 definition tests pass33/33. All15 feature review dimensions carry45 reviewed clauses and224 exact referent occurrences; the full requirement/leaf/channel applicability tests pass5/5 and the actual ProductDefinition generator passes schema/public validation. Prior criterion fingerprints and PXD-098 remain unchanged; the current correction and P0-07 fingerprints are recorded in `direct-definition-criteria-review.json`. PDP-3 public-schema errors are separately open. This approves direct source criteria only; task dependencies, the historical task ledger, independent acceptance, runtime admission and Lifecycle receipts remain separate.

### PXD-106 — Renew exact capability and schema source criteria after reference repair

The coordinator reviewed the repaired active source selectors and the preserved simulation/edit contract corrections. All462 capability and owner-adjudication joins resolve actual operation, channel and authority records; all14 existing-operation bindings resolve their exact nested wire schemas. Stream consent selects the actual consent boundary, and valid foreign authorities fail closed. PXD-101/103 authorize only their explicit reference deltas to immutable PXD-098 referents. The frozen capability/schema/narrowing/NFR/output-producer/quality suites pass35/35, the complete feature/channel suites pass5/5, and the actual ProductDefinition projection passes schema/public validation. `direct-definition-criteria-review.json` retains PXD-096 reopening and prior approvals as history and records the renewed current source fingerprints. This closes the direct selector correction only; migration completeness, dependencies, qualified independent acceptance, runtime admission and Lifecycle phase evidence remain separate.

### PXD-107 — Approve corrected generic journey source dependency

The delegated coordinator materially reviewed the optional Tools journey grammar at `cb4feaeb23afdd00c048fb9014c4b38c9b8fc506`. Corrected exact source passed 38 tests, type checking, build and package consumer verification with 14 stable source pins. The initial staging race and corrective commit are recorded in `docs/implementation/verification/pdp-38/tools-generic-journey-source-review.json`. Approval covers source dependency correctness only; future actor/source fields, installed publication, independent acceptance and Lifecycle currentness remain unapproved.

### PXD-108 — Retain pending migration locators across reviewed source changes

Five historical locator rows retain their original target digests. Their current source values are recorded separately in `pending-locator-current-source-observations.json`, following the reviewed local-observation and anonymous-track source corrections. These routes remain pending and semantic equivalence is not asserted; no migration or phase acceptance count changes.

### PXD-109 — Approve optional step actor and source-provenance dependency

The delegated coordinator reviewed Tools source `00618e036ea706d3165e9d8ca53ae14f37fa6f52` against the exact PXD-107 source commit. Only optional step `actorRefs` and `sourceRefs` are added to the parsed schema; every other schema value and legacy required field is unchanged. Actor references require the existing actor-owner resolver and fail on absent, foreign or throwing resolution; malformed and duplicate references fail. Source references are provenance, not proof of ownership or authorization. All43 tests, type checking, build and the four-export built consumer pass with14 stable source fingerprints. `docs/implementation/verification/pdp-38/tools-journey-actor-source-review.json` records the exact source and logs. This approves a necessary source contract only; installed publication, qualified Tools-owner/independent acceptance and Lifecycle currentness remain unestablished. PXD-107 remains immutable history.

### PXD-110 — Count indexed normative rules at their exact owner clauses

The coordinator reviewed the obligation census correction that resolves stable rule indexes to the existing same-file owner clause. Index metadata no longer substitutes for normative meaning or creates a second obligation. Missing or foreign selectors and conflicting owner clauses sharing an identity are rejected; exact aliases are counted once. Five focused tests pass, covering exact resolution, foreign and missing clauses, conflicting identities, one anonymous clause indexed under conflicting IDs, and duplicate rows distinguished from legitimate cross-collection aliases. The live census is still changing as outstanding owner contracts are implemented; this decision does not freeze a new denominator or change published completion counts. This approves an enumeration control only and grants no task acceptance, independent review, runtime admission or Lifecycle receipt.

### PXD-111 — Define experience object-version references as exact binding definitions

The delegated Media definition owner selects exact per-object version-binding definitions for the public experience specification's `objectVersionRefs`. Tools source `00618e036ea706d3165e9d8ca53ae14f37fa6f52` resolves this array using the external `object-version` kind and does not require issued runtime instance identifiers. Each projected reference must resolve to the applicable step's typed version binding, declaring canonical tuple fields and request, result or local-revision obligations. A reference to an arbitrary contract or another step's binding is insufficient. These are definition references: execution must supply the actual owner-issued version and enforce tenant, identity, freshness and comparison rules. Genuine inapplicability requires an exact source-owned applicability contract; an unexplained empty array is incomplete. This is a semantic selection for implementation, not approval of the resulting projection, a runtime version issuance, independent acceptance or Lifecycle currentness.

### PXD-112 — Bind generated outputs to their real input origins

The delegated Media definition owner requires output registration to distinguish source-derived, request-originated and hybrid generation. Pure typed text or intent must not be converted into a fictitious media artifact merely to satisfy a nonempty source-media list. A request-originated output must instead bind the exact immutable accepted request snapshot, its canonical fingerprint, operation/schema versions, tenant/principal/purpose and selected implementation/profile, through an authoritative owner read. The accepted request snapshot is part of the existing logical job/request contract; this decision does not fabricate an issued snapshot or assert a legacy transport exposes it. Any real media, voice or other versioned input remains separately required with its exact governed version and current rights/consent. A hybrid request cannot choose the request-only branch to omit such inputs. Preserve source-derived registration requirements and deny missing, foreign, stale, mixed or mismatched origins before registration. This authorizes the exact source adapter and typed conditional registration contract needed to complete text-to-speech and other generated-output experience definitions. The resulting implementation and fixtures require material review. No runtime registration, provider qualification, permission grant, independent acceptance or Lifecycle receipt is issued.

### PXD-113 — Preserve genuine optional animation reference inputs

The delegated Media definition owner selects source-free authoring for the intent-authored animation leaves whose exact typed input is `optional-rig-scene-or-media-references`. Their rig, scene or media-reference slot may be absent. If supplied, it must still satisfy the existing closed reference schema and exact governed-version, authorization and provenance requirements; optionality never permits a malformed or unauthorized supplied reference. Motion-capture and every other source-required inference or transformation retain their mandatory real inputs. Align the exact operation schemas and generic request adapters with this distinction and test omitted optional input, valid supplied reference, invalid supplied reference and absent mandatory intent or capture input. The scene/edit outputs remain versioned definitions, not executed or rendered media. This authorizes a bounded semantic correction; implementation, direct-criterion revalidation and acceptance remain pending. No source or runtime version is fabricated, and no independent acceptance or Lifecycle receipt is granted.

The exact subsequent source observation in `docs/implementation/verification/pdp-38/coordinator-animation-input-optionality-review.json` confirms the selected optionality already exists: all25 optional-reference slots may be absent, while the separate motion-capture source remains mandatory. The24 intent-authored definitions are preserved; no additional optionality schema rewrite is required. Truth's five generic request-contract tests include the full24-member omission/supplied-reference cohort and reject malformed or shifted inputs and an artificially mandatory slot. This resolves the reported optional-slot contradiction for that observed source cut only; it does not accept the complete trust cohort or renew an entire task criterion.

### PXD-114 — Inspect the exact owner meanings behind stable P2 indexes

The coordinator preserves the persisted PDP-2 normative index identities and selectors while requiring every declared rule reference to resolve its actual owner clause in the same source document. Local fragment references are supported; missing, malformed and foreign targets fail the source census. Semantic summaries now use the selected owner meaning instead of the index label. Thirteen focused census and generator tests pass, including exact clause resolution, stable index identities, duplicate owner rejection and stale-output controls. `coordinator-owner-rule-index-review.json` records the current source hashes and census observation. This source-control review does not accept a task, an independent review, a runtime or a Lifecycle receipt; integrated generation and acceptance still require their own frozen verification.

### PXD-115 — Complete required finite CLI definition contracts

The delegated Media definition owner authorizes exact finite command definitions for the CLI families required by the migration and PDP interface criteria. Each new command must bind a real source-owned canonical action and operation/version, declare its complete typed input/output, authority, error, idempotency, wait, cancellation and unknown-outcome semantics, and supply positive and adverse definition cases. Reuse existing canonical owners; where a logical operation is missing, define that operation explicitly before binding the command. Preserve historical fixture registries and transport observations. A new definition must not be labeled as an existing executable, endpoint equivalent, published CLI or admitted runtime. Absent production deployment does not justify leaving an otherwise authorized definition incomplete. The completed finite population requires coordinator material review and integration verification; this decision grants no independent or phase acceptance.

### PXD-116 — Select explicit primary experience outcomes without dropping source outcomes

The delegated Media definition owner requires each of the thirty experience journeys to declare one explicit primary desired outcome drawn from that journey's exact existing PDP-0 and experience source outcomes. The public ExperienceSpecification scalar desiredOutcomeRef must project this authored selection; array order, a label match or the first source member cannot select it. Preserve every existing plural source outcome and the completed ProductDefinition mappings. Where the source sets do not agree, reconcile the exact journey purpose and outcome-producing steps before making a selection. Record all thirty choices with their source references and positive/adverse definition cases. A primary selection does not assert that all journey effects have executed or that secondary outcomes disappeared; complete source semantics and dependency/independent gates remain required. The resulting selections require material coordinator review and grant no runtime or phase acceptance.

### PXD-117 — Reassess the corrected phase-noise measurement result

The coordinator found that the phase-noise-floor leaf described mastered audio as its output although the capability produces a measurement record. The source owner is correcting the result and quality/output applicability. P0-01 current corrective review is pending a stable source cut, exact output/schema and adversarial substitution checks, and material coordinator review. Preserve PXD-106 and earlier approvals as historical evidence. This bounded correction does not reopen unrelated completed criteria, grant task dependencies or independent acceptance, or issue a Lifecycle receipt. Changed feature referents remain separately reviewable under the existing fail-closed applicability safeguard.

### PXD-118 — Complete four phase definitions; defer closure and evidence

The user narrowed the current execution pass on October 9, 2026: complete correct, complete, comprehensive, production-grade PDP-0 through PDP-3 definitions, with parallel Luna implementation coordinated by the primary agent. Actual closure, evidence collection/production, acceptance receipts and convergence are deferred. Ordinary source tests, schema validation, projection integrity, negative contract fixtures and deterministic rendering remain required engineering validation. Existing evidence, acceptance history and the original 38-task ledger are preserved without promotion. Missing external review or Lifecycle receipts do not stop executable definition work and do not become fabricated approvals. Runtime deployment, qualification, standalone Explorer work, release and commercial activation remain excluded. The current override is recorded at the top of the 38-task execution mandate.

### PXD-119 — Author exact Media definition contracts under delegated ownership

The delegated Media definition owner authorizes source authorship of the remaining Media-owned contracts in the thirty-eight-task PDP-0 through PDP-3 scope. Each contract owns its explicit types, applicability, actor and object/version bindings, authority and policy conditions, effects, finality, failure and recovery semantics, and references to its exact upstream dependencies. Logical consumer adapters must identify their normalized schema and map it to the actual referenced producer schema; they cannot label a different payload as an existing wire contract. A Media definition can describe an unimplemented operation or host adapter while preserving explicit non-admission and non-equivalence to historical runtime observations. Source decisions belong in their owning contracts and remain subject to material integration review and positive/adverse engineering validation. This authoring authority replaces temporary decision-reference placeholders; it does not declare unfinished contracts complete, approve independent reviews, qualify a package or provider, or issue acceptance or Lifecycle evidence. Existing bounded decisions remain controlling for their specific selections, including completed intent mappings and template/layout choices.

### PXD-120 — Record claim-scoped current-owner migration observations

The delegated Media definition owner reviewed ten exact migration source claims against their current owner targets and records their current serialized target digests in `migration-current-owner-target-observations.json`. The prior source-impact bytes, historical target digests, and prior review artifacts remain historical evidence. For `MPSEM-0181-C002`, the current reuse policy explicitly requires inspecting existing Ghatana-owned streaming modules and their public contracts before selecting a new stack, reusing a fitting module for the exact admitted capability/profile, and documenting the concrete requirement and evidence when none fits. The remaining claims retain their cited meaning in their current exact owner targets, including profile-bound model settings, source-truth inventories, structured partial/unknown outcomes, finite command registries, minimal external-stack selection, approved Shared mechanics boundaries, and responsive/accessibility/localization requirements. These observations are limited to claim-level source parity and current target identity. Acceptance effect is none: they do not grant task or phase acceptance, independent review, implementation, qualification, runtime admission, or Lifecycle evidence.

### PXD-122 — Review current P0 capability semantics and trust reconstruction

The delegated Media definition owner reviews the current P0 capability contracts as the authority for capability meaning, broad success-output artifact types, output provenance, and epistemic disposition. The active trust reconstruction view must match each capability's current typed input and output references and must select exactly one source-defined result branch where variants are declared. Historical trust values remain preserved as observations; current-source parity does not assert historical semantic equivalence. These records remain definition-only and do not declare implementation, qualification, runtime admission, acceptance, or Lifecycle evidence.

### PXD-128 — Define audited result variants for trust reconstruction

The delegated Media definition owner approves explicit result-meaning variants for two rights leaves (`media.rights.consent.reference`, `media.rights.permitted-use.evaluate`), four spatial generation leaves, eleven simulation pass leaves, eighteen editing leaves, seven quality leaves, and twenty-six delivery leaves. These are nested P0 semantic result variants under each existing broad `successOutputs` artifact type; they do not change output artifact types, runtime schemas, wire contracts, qualification, or admission. Result selectors must use exact `resultKind` plus applicable provenance and epistemic fields. Rights variants distinguish a consent reference from an evaluated permitted-use result; editing distinguishes edited artifact from project change and marks source derivation only on the artifact branch; quality distinguishes observation from bounded repair plan; delivery distinguishes package from explicit delivery outcome and marks source derivation only on the package branch. The four spatial results are reconstructed outputs with exact output kinds for text-to-3D, 3D asset creation, 360-degree media, and spatial audio; provenance is source-free generation unless an authorized source was actually consumed, in which case it is source-derived. Each of the eleven simulation pass outputs is source-derived and estimated/inferred; measured or ground-truth claims require exact evidence and qualified domain-owner authorization and remain unclaimable absent both. Reference presence alone does not select source derivation. Exact IDs, implementation pins, and regression evidence are recorded in the current-source review artifacts after validation. This decision does not grant task acceptance, independent acceptance, implementation qualification, runtime admission, or Lifecycle evidence.

### PXD-129 — Correct P0 phase-analysis identity and result-only effect meanings

The delegated Media definition owner reviewed the exact P0 source and result contracts. The broad audio-analysis leaf `media.audio.analysis.analyze.phase` describes phase analysis but does not name a phase-noise-floor metric, so its output remains the generic typed audio observation/measurement record with method and limits; the specialized `phase-noise-floor-measurement-record` remains on `media.master.audio.phase-noise-floor-analyze`. The generic leaf's result requires method/scope identity for measurements, discloses evidence and uncertainty for estimates, and preserves unsupported dimensions as UNKNOWN or ABSTAINED. Its active trust output and quality applicability now match that broad type; the existing PDP-1 operation was read as context and not changed.

The same review removed operation/finality claims from the P0 meanings for `media.artifact.derive` and `media.artifact.output.register`. Their results retain source/profile/purpose/rights and candidate/version/lineage/digest/policy/target distinctions while stating that P0 meaning alone does not establish dispatch, job creation, mutation, persistence, registration, or finality. The result contract population, handoff negatives, phase/source semantics, animation provenance, variant joins, and separate master phase-noise measurement checks pass in the 20-test focused PDP-0-A suite. This authorizes these source corrections only; no implementation, qualification, runtime availability, task or phase acceptance, independent review, or Lifecycle evidence is claimed.

### PXD-130 — Reconcile current migration claims and refresh P0 source observations

The delegated Media definition owner reviewed all 129 exact claims in `docs/migration/current-master-plan-claim-dispositions.json` against their current owner sources. No applicable PDP-0 meaning remains only in the historical master plan. Five records are corrected: the inbound-graduation claim is qualified by GAP-04's `resolved-for-in-progress-record` status and separately governed cutover policy; GAP-01 is routed to its current migration and consumer owners; the PDP-0/PDP-1 phase mapping points to both phase authorities; and two cross-phase acceptance/work summaries are classified as execution-only under the current sequential plan's phase and Explorer boundary. All claim-level dispositions remain non-accepting.

The additive P0 migration observation artifact now records the current source-file digests and exact target-value digests after the completed P0-A and P0-B source changes. Prior target digests and immutable PXD-108 historical observations remain preserved. These source observations do not assert historical semantic equivalence, independent review, implementation, qualification, runtime admission, task or phase acceptance, or Lifecycle evidence.

### PXD-131 — Reconcile P0-06 measurement identity and quality applicability

The delegated Media definition owner reviewed the four business-intent measurement contracts and their current 462-capability applicability sources. The bounded-provider execution intent now uses the exact description of its defined capability-intent/profile-pair measure; the measure retains an explicit denominator, unit, missing-evidence behavior, and non-gating PDP-1 operation context. The 25 stale output-shape snapshots in the 1,848-row measure applicability binding index now match the exact current P0 capability output types. The authorized speaker-identification quality row now includes its typed authorized speaker-reference input and purpose/consent authority. Source checks pass for the 1,848 measure applicability pairs, all 462 quality capability rows, and the exact measurement and time/fidelity rules. Baselines remain `NOT_EVALUATED`, targets remain `NOT_SET`, and quality measurement/calibration/qualification remain `NOT_EVALUATED`. This approves only these bounded current-source definition corrections; no metric observation, qualification, runtime admission, historical acceptance renewal, phase acceptance or Lifecycle evidence is granted.

### PXD-132 — Resolve exact-leaf channel applicability and preserve downstream screen scope

The delegated Media definition owner reviewed all 11 channel mappings across the 462 current capability leaves and all 38 requirement groups. Every leaf has an explicit channel/profile disposition; Web applicability is limited to 77 source-bound leaves, and the remaining 385 are explicitly non-applicable. API, CLI, Agent and Event roles remain distinct; logical API scope does not imply HTTP, gRPC or SDK parity, and channel applicability does not claim implementation or availability. Each requirement group now records that exact-leaf channel applicability is defined in `capability-leaf-review.yaml` while screen/action bindings remain pending P0-009. The coverage document already matches the current source-derived denominator. The current-source feature review separately refreshes two delivery result snapshots and effect-scope counts after the P0 capability update; its historical pins remain unchanged. Focused channel, feature-review, requirement and readiness checks pass. This approves current definition/status alignment only; screen or journey completion, implementation, runtime admission, independent acceptance, phase acceptance and Lifecycle evidence remain separate.

### PXD-133 — Record the current P0 bounded-resource rule against its historical review

The coordinator reviewed the PXD-098 `qualification-policy.yaml#decisionRules` referent after P0-02 added the fail-closed admission rule at index 4. `feature-review-qualification-policy-current-source-observation.json` preserves the exact historical referent digest and records the current digest and the single inserted rule; it makes no semantic-equivalence claim and does not alter the historical PXD-098 review artifact. The resolver accepts only this exact source path, historical/current hash pair and path delta, and rejects stale or substituted observations. Focused channel, feature-review and current-source tests pass 14/14. This records a current-source observation and approves the bounded P0 admission rule; it does not establish runtime resource availability, qualification, task or phase acceptance, independent review, or Lifecycle evidence.

### PXD-134 — Review exact P0 requirement-group intent traces

The delegated Media definition owner reviewed the eight previously human-pending groups—ARTIFACT, JOB, STREAM, PROFILE, CAPABILITY, HEALTH, RIGHTS, and PROVENANCE—against their scoped obligations and capability leaves. Their exact canonical intent fits are now owner-reviewed, including `media.intent.deliver` for STREAM and `media.intent.manage-artifact-lifecycle` for PROVENANCE; the focused source test rejects either omission. PROJECT remains pending because `media.project.review` does not define its revision, review scope, action, or decision authority, so the available intent proposals do not support a precise owner selection. The other 29 groups retain their existing canonical trace state. This is a bounded requirement-to-intent definition review and does not approve P0-010 acceptance, exact screen/action bindings, PDP-1 operations, implementation, runtime admission, or Lifecycle evidence.

### PXD-135 — Resolve exact-version project review meaning

After independent source reviews, the delegated Media semantic owner adopts the existing `media.intent.review-exact-version` and `media.goal.review-trustworthy-output` meaning for `media.project.review`. The capability takes one exact immutable `versioned-project`, a non-empty declared purpose, one or more scopes from quality, rights, provenance, and approval, and one action from comment, approve, reject, or request-changes. Current trusted owner policy must assign the actor authority for that exact version, purpose, and scope and provide an explicit expiry disposition; a role label, caller claim, or prior approval is insufficient, and the caller cannot extend or renew the assigned authority. The typed result links the action and scoped evidence to that version without mutating it; review approval does not grant rights clearance or publication authority. Missing or stale version, scope, purpose, evidence, authority, or expiry disposition blocks the review or remains `UNKNOWN`.

The PROJECT requirement trace now includes the exact-review intent, and J-21 names that intent directly. This resolves a PDP-0 normative definition gap using existing owner sources; it does not grant any actor permission, assert runtime support, accept P0-010, define PDP-1 wire mechanics, or issue independent acceptance or Lifecycle evidence.


### PXD-136 — Bind the migration example claim to five P0 persona journeys

The delegated Media definition owner resolves `MPSEM-0077-C002` as first-class persona/example coverage in PDP-0. The current owner source represents educational/research, marketing/campaign, archival/historical, independent-creator, and developer/operator contexts with the exact `educator-or-researcher`, `campaign-producer`, `archive-restorer`, `independent-creator`, and `integrator` personas. The marketing and archival contexts are explicit in their persona descriptions. Each persona's exact `typicalGoals` is joined to its current `journey-catalog.yaml#outcomeCoverage` entry, whose proposed journey references resolve to canonical J-IDs. Review rejects an omitted, weakened, or substituted persona, goal, or proposed journey binding. This establishes persona-to-goal-to-proposed-journey example coverage only. It does not claim screen/action completeness, named journey completeness, market validation or adoption, runtime support, or phase acceptance.


### PXD-137 — Reconcile five bounded P0 migration material reviews

The delegated Media definition owner corrects five current-source candidate reviews. `MPSEM-0078-C003` binds the P0 trust/reconstruction requirement to P0 semantic inputs and outputs; a PDP-1 operation contract is not a P0 prerequisite. `MPSEM-0181-C001` uses the current finite capability-leaf wording while preserving its exact stream-profile requirement. `MPSEM-0278-C001` binds the current six-dimension rule by its exact current source selector. `MPSEM-0367-C002` binds the P0 access-revocation and external-erasure state meanings and the explicit no-remote-recall action; prior P1 material observations remain historical and no P1 source is changed. `MPSEM-0475-C003` binds the CLI channel proposal and its typed batch-command definition: exact commands and installed behavior remain un-authored, and no executable or channel behavior is admitted. These are bounded source-definition corrections only; they grant no runtime support, qualification, implementation admission, independent review, task or phase acceptance, or Lifecycle evidence.


### PXD-138 — Review current PDP-0 criteria within the sequential phase boundary

The coordinator reviews the current source cuts for direct criteria P0-01, P0-02, P0-05, P0-06, and P0-07 under the sequential completion plan. PDP-0 owns stable capability intent and outcomes, product-level typed meaning and honest bounds, policy and trust authorities, measure definitions and applicability, and feature/channel applicability. Exact PDP-1 operation and wire-schema bindings, PDP-1 state machines, PDP-2 component contracts, and PDP-3 screen/action behavior are downstream handoff work and do not reopen these P0 criteria.

The current 462-leaf capability set, requirement and journey joins, P0 profile/bounds, policy authority, and 1,848 quality-applicability pairs are reviewed against the current sources and negative tests recorded in `direct-definition-criteria-review.json`. PXD-117 is resolved at the P0 semantic level: phase-noise analysis yields a typed measurement record with its method and scope, not mastered audio; trust and quality applicability use that record. Its exact PDP-1 wire schema remains deferred. Unknown bounds and measurements remain explicit and do not receive invented defaults, targets, or qualification.

P0-07 resolves the current 15 review dimensions, 38 requirement groups, 462 capability leaves, and 11 channel/profile mappings. Web applicability is limited to the exact 77 journey-linked leaves, and the current CLI channel remains `NOT_ADMITTED`. The PXD-098/PXD-105 historical pins remain unchanged; the additive PXD-123 observation records the current J-21 Web context and confirms that the CLI record is unchanged. The exact bounded P0-07 gate passes 8/8 on the recorded current source cut.

These approvals apply only to the five current P0 direct-definition criteria and their pinned source cuts. They do not declare PDP-0 development-complete, accept P0-010 or any task, define downstream contracts, establish implementation or runtime availability, or issue independent acceptance or Lifecycle evidence. Historical criterion decisions and fingerprints remain preserved.

### PXD-139 — Approve bounded PDP-0 migration source meanings

The coordinator approves the bounded source-semantic route for the five exact PDP-0 claims recorded in `migration-p0-current-material-review.json`: MPSEM-0078-C003, MPSEM-0181-C001, MPSEM-0278-C001, MPSEM-0367-C002, and MPSEM-0475-C003. Each approval is bound to the exact source text and current owner target selectors, required phrases, and serialized target hashes recorded in that artifact. Prior source and target digests remain historical.

The reviewed dispositions preserve the P0/P1 handoff: capability trust and reconstruction are defined at P0 semantic-input/output scope without requiring a PDP-1 operation contract; streaming requirements remain capability/profile meaning with runtime availability unestablished; qualification uses the current six-dimension rule at `/decisionRules/6` while the former `/decisionRules/5` locator remains historical; revoking access blocks new reads, reuse, and dispatch while external erasure remains unconfirmed and remote recall is not claimed; and safe bounded CLI rendering remains proposed with exact commands and installed behavior unauthored and CLI execution `NOT_ADMITTED`.

This coordinator approval records bounded source meaning only. The owner observation fields and their history are preserved. Acceptance effect is none; runtime status remains `NOT_EVALUATED`; CLI admission remains `NOT_ADMITTED`. This decision does not accept a task or phase, claim implementation or qualification, require Lifecycle evidence, or establish release or production readiness.

### PXD-140 — Reconcile the current PDP-1 relationship population

The coordinator reviewed the current 13 relationship records against the 39 domain objects, 38 typed identity contracts, and their exact PDP-0 source references. All 13 relationship IDs and endpoints resolve to canonical object identity tuples, require same-tenant references, and define cardinality, exact-version, lifecycle, and deletion behavior. The four PXD-119 owner-defined records bind current scene/model, animation/property, derived-artifact, and assessment-subject concepts to those existing identities. The implementation plan's count of 11 predates these current source records; the 13-record source population is retained without dropping an applicable relationship. Derived-artifact lineage is owner-defined as acyclic, while persistence enforcement remains unverified.

The focused identity and relationship suites pass 12/12, including negative dangling-reference, tenant-scope, and wrong-version checks. This approves the 13 logical relationship definitions for PDP-1 development review only. Storage constraints, runtime/wire parity, implementation, task or phase acceptance, independent review, and Lifecycle evidence remain unestablished.

### PXD-141 — Review the current PDP-0 idempotency and applicability source impact

- **Authority:** user-delegated Media product-definition ownership; coordinator current-source impact review under the sequential PDP development plan.
- **P0-01:** approve the added `media.job.submit` idempotency-expiry invariant in `capabilities.yaml`: PDP-0 selects no product-wide evidence duration; expiry, deletion, or unavailability does not resolve a prior job/effect and preserves `UNKNOWN_OUTCOME` for the same scoped identity until authoritative reconciliation; a fresh key/request/effect cannot bypass unresolved work; artifact-retention expiry is independent. Exact per-operation duration, storage, lookup, and expiry behavior remain PDP-1 work.
- **P0-02:** the invariant adds no numeric resource bound, fabricated default, request/result wire schema, or claim that expiration makes a consequential operation safe to repeat. Product-level bounded input/output meanings remain unchanged; the duration is expressly `NOT_DEFINED_BY_P0`.
- **P0-06:** the current capability source and quality review were rechecked. The addition changes no measure definition, denominator, applicability decision, or qualification state; the 1,848 capability/measure joins remain unchanged and measurements remain `NOT_EVALUATED` where specified.
- **P0-07:** the current capability source and feature/channel population were rechecked. The addition changes no feature, requirement, or channel/profile applicability decision. The refreshed animation-property-owner observation records PXD-140 source-refresh metadata; its exact relationship content remains a downstream referent and does not approve PDP-1 relationships or alter P0 applicability.
- **Verification:** current bounded P0-01, P0-02, P0-06, and P0-07 suites passed 18/18, 11/11, 10/10, and 8/8 respectively, with source-boundary and negative cases. Current source hashes are recorded only in the corresponding `currentCorrectiveReview` entries of `direct-definition-criteria-review.json`; PXD-138 and all historical fingerprints remain unchanged.
- **Limits:** these four direct-definition criterion reviews do not declare PDP-0 `DEV_COMPLETE`, accept P0-010 or any task, select a PDP-1 duration/schema, establish implementation, qualification, runtime availability, independent acceptance, or Lifecycle evidence. Acceptance effect is none.

### PXD-142 — Approve bounded current-source PDP-0 semantic corrections

The coordinator approves the current P0 meaning for the three corrected capabilities: `media.project.source-asset.attach` takes the exact immutable source-asset version and exact selected project version; `media.artifact.derive` binds exact source versions, the selected transformation profile and configuration digest, requested output type and byte budget, purpose, and rights context; and `media.artifact.output.register` treats lineage as an explicit set where an empty set means source-free output generated from the request. Registration requires an authorized workspace; a project-targeted registration requires its exact project version for stale-version checking, while workspace-only registration may omit it.

The five corrected conditional output families in upload, upload-resume, import, inspect, and file transcription are not guaranteed on every success; their unconditional success outputs remain required. The additive current-source review updates only the three current input-type projections and related quality metric-subject input projections. The quality/applicability dispositions, measurement and qualification states, channel applicability dispositions, and historical PXD-121/PXD-122/PXD-141 source pins remain preserved. The current trust overlay identifies the three input projection deltas without changing historical trust rows, output branches, mismatch counts, or acceptance effects.

The combined changed-source P0 regression suite passes 62/62. The finite PDP-0 readiness gate passes P0-01 through P0-08; P0-08 passes 95/95, and all current 462 capability and requirement identities resolve with the corrected stable handoff. The exact source fingerprints, verification counts, and handoff are recorded in `direct-definition-criteria-review.json`, `p0-existing-operation-semantic-corrections-current-source-review.json`, and `pdp-0-phase-dev-status.json`.

This decision approves the bounded current-source definitions and confirms the development-only PDP-0 handoff. It does not approve PDP-1 wire schemas, implementation, qualification, runtime admission, independent certification, Lifecycle receipts, deployment, commercial release, or production readiness. Acceptance effect is none beyond the recorded PDP-0 `DEV_COMPLETE` development status.

### PXD-143 — Approve reference-only PDP-1 payloads for exact audio-analysis outputs

Under the user's delegated authority to resolve appropriate owner decisions after review, the coordinator approves a narrow PDP-1 wire representation for the twelve exact non-phase audio-analysis success artifact types: `speech-music-nonspeech-segmentation-observation`, `audio-loudness-measurement-record`, `audio-peak-measurement-record`, `audio-clipping-detection-observation`, `audio-noise-measurement-record`, `audio-spectral-analysis-measurement-record`, `audio-channel-analysis-measurement-record`, `audio-beat-onset-detection-observation`, `audio-silence-detection-observation`, `audio-source-separation-diagnostic-record`, `audio-timing-assessment-record`, and `speech-intelligibility-assessment-record`. Each keeps its own exact P0 `artifactType`; its closed P1 payload requires only an opaque versioned `reference` to that output artifact/version. The existing generic `typed-audio-measurement-or-observation-with-method-and-limits` output remains assigned to `media.audio.analysis.analyze.phase` only.

This is a wire identity representation only. The reference does not establish its namespace, target resolvability, persistence, availability, record contents, measurement method or value, units, thresholds, uncertainty, quality, implementation, or qualification. No measurement fields or `media.domain.quality-assessment` mapping are approved by this decision. The exact P0 output meanings and their distinctions remain authoritative; all details left unknown by P0 remain unknown.

This decision authorizes the twelve type-specific P1 schemas and mappings and the corresponding finite development tests. It does not accept PDP-1, claim implementation/runtime availability or qualification, or grant independent certification or Lifecycle evidence.

### PXD-144 — Preserve exact PDP-1 success-output identities for capability operations

Under the user's delegated authority to resolve appropriate owner decisions after independent source review, the coordinator approves the following finite P1 output-schema corrections. The exact P0 success-output `artifactType` remains the discriminator for each capability; `REJECTED` and `UNKNOWN_OUTCOME` continue to carry no output claims.

- `media.artifact.delete` uses `artifact-lifecycle-observation-access-revoked-hold-pending-erasure-confirmed-or-external-unknown`. Its closed payload identifies the exact requested governed artifact (`artifactId`, `versionId`) and a `state` selected only from P0's six lifecycle states: `ACCESS_REVOKED`, `BLOCKED_BY_HOLD`, `ERASURE_REQUESTED`, `PHYSICAL_ERASURE_PENDING`, `ERASURE_CONFIRMED`, and `EXTERNAL_ERASURE_UNCONFIRMED`. A success-only exact-equality rule binds both identity fields to the request. A successful observation is distinct from the lifecycle state; only `ERASURE_CONFIRMED` reports confirmed erasure, and no state implies recall of external copies.
- `media.artifact.share` uses `artifact-sharing-grant-observation`. Its closed payload echoes the exact governed artifact and recipient/sharing-scope input identities and records `REQUESTED`, `CONFIRMED`, or `UNKNOWN` as the grant disposition. Success-only exact-equality rules bind both identities to the request. These domain dispositions remain distinct from the operation result envelope. No grant identifier, persistence, recipient access/download, or publication is implied.
- `media.artifact.share.revoke` uses `artifact-sharing-revocation-observation-confirmed-or-unknown`. Its closed payload preserves exactly one existing P1 target alternative (one exact sharing-grant reference or one artifact-recipient scope) and records `REQUESTED`, `CONFIRMED`, or `UNKNOWN`. A success-only variant-and-identity equality rule binds the returned target to the selected request alternative. The disposition remains distinct from the operation result envelope; it does not establish recall, remote-copy deletion, or physical erasure.
- Video keyframe start and end outputs retain `candidate-video-keyframe-artifact`; intermediate output retains `candidate-video-keyframe-sequence-artifact`. Their closed payload is only an opaque versioned reference to the exact output type. It does not establish referent contents, persistence, availability, frame count, timing, continuity, or a completed video.
- `media.rights.attestation.record` retains `asserted-rights-attestation-record` with a closed opaque-versioned-reference payload. It is an assertion record, not independent verification or proof that a right is valid, current, or sufficient.
- `media.speech.synthesis.dub` retains `candidate-dubbed-media-artifact-with-speech-sync-provenance` with a closed opaque-versioned-reference payload; no finality, format, or synchronization quality is implied. `media.speech.synthesis.speaker.clone-authorized` retains `derived-authorized-speaker-voice-profile-record` with the same reference-only boundary; profile contents, identity, usability, and sufficient rights are not implied.
- `media.capability.discover` returns a dedicated closed page wrapper with `records`, an array of zero to one hundred full existing typed `declared-capability-and-compatibility-result` objects, and optional non-empty `continuationToken` (`opaque-continuation-token`, maximum 512 characters). The record count is at most the requested `pageSize`, whose P0 bounds are 1–100; no additional metadata is introduced.
- `media.speech.synthesis.streaming` selects the existing exact `speech-artifact-with-voice-rights-and-execution-provenance` schema. A stream-session result is not selected because P0 establishes no streaming runtime, chunking behavior, or latency.

These decisions authorize the corresponding exact P1 output schemas, mappings, and finite positive/negative development tests, including rejection of wrong echoed identities/target variants, out-of-bound pages, overlong continuation tokens, and extra fields. Reference-only payloads do not establish referent namespace, resolvability, persistence, availability, contents, implementation, or qualification. The corrections do not claim runtime availability, qualify a provider, accept PDP-1, or grant independent certification or Lifecycle evidence. The input-slot mismatches for sharing/revocation remain separate P1 work.

### PXD-145 — Reconcile required PDP-1 capability input slots with exact P0 types

Under the user's delegated authority and after an independent source audit, the coordinator approves the following finite P1 input-schema decisions for `media.artifact.delete`, `media.artifact.share`, `media.artifact.share.revoke`, and the 29 capabilities whose required `input2` slot was currently mapped as optional: `media.generate.audio.foley`, `media.generate.audio.music.continue`, `media.generate.audio.music.vary`; `media.generate.image.condition.depth`, `.condition.edge`, `.condition.pose`, `.condition.segmentation`, `.control.palette`, `.control.reference`, `.control.style`, `.layout-to-image`, `.multi-reference`, `.sketch-to-image`; `media.generate.spatial.compose-3d`, `.generate.novel-view`, `.reconstruct.camera`, `.reconstruct.depth`, `.reconstruct.multiview`, `.relight-3d`, `.representation.gaussian-splatting-adapter`, `.representation.nerf-adapter`; `media.generate.video.drive.speech`, `.reference-video`; `media.speech.synthesis.dub`, `.speaker.clone-authorized`, `.speaker.condition`, `.speech-to-speech`, `.speech.translate`, and `.voice.convert`.

Each mapping must preserve the exact current P0 slot `sourceType`, `required` flag, cardinality, and declared alternatives. The approved input schemas use closed, operation-appropriate tagged variants. For artifact-bearing source types they carry the exact immutable artifact identity (`artifactId`, `versionId`) or the already-defined canonical identity form for the exact source object; non-artifact data and control inputs do not get misrepresented as artifact IDs. Source-type tags are caller declarations, not proof that the referenced content has that subtype. For the composite P0 source types `source-video-or-scene-artifact`, `source-camera-or-multiview-data`, `source-depth-or-image-data`, `source-spatial-assets-and-scene`, and `source-media-with-speech-artifact`, P1 represents one exact immutable reference tagged with the unchanged broad P0 `sourceType`; it does not infer separate variants or component cardinality. The trusted owner-side resolver must establish that the referenced object satisfies the whole composite meaning before effect. For source-bearing inputs, the trusted owner must resolve the exact identity and check actual source kind, tenant/scope, current rights and consent, purpose, and applicable bounds; missing, stale, mismatched, unauthorized, or unresolvable inputs block or remain `UNKNOWN` without dispatch or inferred source lineage. Non-artifact authored control inputs such as palette and style text are validated as untrusted request content and are not resolved as immutable sources or treated as rights evidence.

For `media.generate.image.multi-reference` and `media.generate.spatial.reconstruct.multiview`, one required typed P0 slot is represented as a non-empty typed-reference array of 2–8 elements. The maximum of eight is an explicit conservative P1 request bound selected for this wire contract, not a P0 limit. Every member retains its own exact version and receives the same kind, scope, and authority validation.

`palette-control-intent` and `style-control-intent` remain distinct required non-artifact input types. P1 represents each with a closed payload requiring a non-empty authored `text` description of 1–4096 characters, matching the existing P1 text-intent request bound. This is a selected P1 request shape, not a P0 field/value grammar. The text is untrusted intent: it establishes neither source-artifact lineage nor rights, likeness authority, exact palette/color output, style fidelity, or output quality. Applicable rights and effect authorization remain separate preconditions.

`media.speech.synthesis.speaker.condition` requires only the existing `USER_CONFIRMED_REFERENCE` branch of the speaker-reference schema, including its speaker, consent, and rights-evidence references. `media.speech.synthesis.speaker.clone-authorized` instead requires an exact authorized source-speaker recording reference; it does not use the speaker-condition/profile identity variant. Consent, rights, purpose, actual recording kind, and current authority are checked independently before effect; the word `authorized` in a discriminator is not authority.

The three artifact operations preserve their P0 inputs: delete takes one exact governed artifact reference and one rights/retention context; share takes one governed artifact, one recipient/sharing scope, and one rights/retention context; revoke takes exactly one sharing-grant-reference or artifact-recipient-scope alternative plus one rights/retention context. The share policy-context slot is required and separate from parameters. These requests preserve identity and typed intent only; they do not establish policy approval, recipient access, remote-copy recall, deletion, or finality.

This decision authorizes the exact closed request schemas, capability-to-operation mappings, owner preconditions, and finite positive/negative tests for these rows. It does not widen P0, make a caller-provided type tag authoritative, infer artifact contents, add runtime admission, accept PDP-1, or grant independent certification or Lifecycle evidence. Other P0 optional input slots retain their own optionality and are not changed by this decision.

### PXD-146 — Close eight existing-operation capability bindings without changing P0 intent

Under the user's delegated authority, after the independent P1 source audit, and consistent with the PDP-0 → PDP-1 handoff boundary, the coordinator approves the following finite logical-contract corrections for the eight existing-operation bindings identified in P1-03. PDP-0 capability identities, slot order, and intent remain frozen. These definitions specify typed request/result meaning and fail-closed behavior; they do not claim transport support, runtime admission, or provider availability.

- `media.artifact.upload`: represent the selected source, workspace/optional project target, content metadata and purpose, and rights/retention/policy references as separate typed fields. Map the exact P0 declared media type and byte length to the upload request; accept P0's prefixed SHA-256 only after validating the complete digest and removing exactly the `sha256:` prefix for the existing bare-hex wire field. Do not put source identity or governance into generic metadata. The existing 1 GiB wire maximum is not widened to P0's 2 GiB bound: reject requests above 1 GiB and retain the bound conflict as unresolved owner evidence. Read/append bytes only from the exact selected source under current authority; if exact bytes cannot be supplied, block before opening a session. A session receipt is not upload completion, verification, or artifact availability.
- `media.artifact.upload.resume`: preserve the exact upload ID, owner-issued authority/session alternative, and workspace identity. Resolve authority and workspace from trusted owner state and require them to match the upload session. Inspect before append; append only exact unacknowledged bytes available from an owner-authoritative source bound to that session. If those bytes are unavailable, block without appending. After a lost acknowledgement, inspect the same upload before any further command; never blindly replay. A completion receipt does not replace the required progress observation.
- `media.artifact.import`: use a closed tagged source union for either an admitted immutable source (with type, length, and digest from authoritative source resolution) or a staged upload (with exact upload ID and version identity). Preserve target, purpose, rights, retention, consent, and policy evidence separately. Block if source facts or required governance cannot be authoritatively resolved. Reject an authoritative source length above the existing 1 GiB wire maximum; do not widen it to P0's 2 GiB bound, and retain that mismatch as unresolved owner evidence. Success requires the import observation; registered-version and verification/quarantine outputs are conditional and may appear only with their exact owner receipts.
- `media.artifact.derive`: preserve exactly one P0 source alternative as a closed tagged source value, and map the exact profile/version/configuration digest, output kind/media type/maximum bytes, and governance inputs. Reject outputs over the existing 1 GiB wire ceiling; do not widen it to P0's 2 GiB bound. Initial success is durable queued-job acceptance only. A registered artifact is a later observation, not an initial success output. Do not infer a project target or CAS revision that P0 does not supply; block if an owner requirement cannot be met from the exact inputs.
- `media.artifact.output.register`: define a closed candidate-with-lineage value carrying the exact candidate identity and owner-authoritative origin binding. Require origin evidence for source-free and source-derived outputs: source-free means `GENERATED_FROM_REQUEST` with empty lineage/source inputs; derived or hybrid means non-empty, exact lineage and matching origin source inputs. Require equality among P0 lineage, request source refs, and origin binding. Project target and expected revision are supplied together or both absent. Reject `byteLength` above the existing 1 GiB wire maximum; preserve the P0 2 GiB versus wire bound mismatch as unresolved owner evidence rather than widening the schema. Never synthesize origin evidence or claim registration without its receipt.
- `media.job.submit`: the P1 value for the existing `typed-operation-request` slot is a closed executable request with exact capability, operation/version, typed values or permitted direct fields, profile, fallback, deadline/budget, purpose, and target context as required by the selected operation. Schema descriptors may describe those values but cannot substitute for them. Map the client idempotency key to `requestId`; compute the canonical fingerprint from the validated request plus trusted tenant/principal context, and ignore or reject caller-supplied fingerprints. Success means durable acceptance and the exact queued-job observation only; it does not mean dispatch or completion.
- `media.provenance.source-lineage.inspect`: use a closed tagged subject union for either an exact artifact/version identity or an opaque execution reference. Do not coerce an execution reference into an artifact ID or silently substitute the separately bound execution-lineage operation. The execution-reference branch remains blocked until its route owner accepts that input and supplies an exact logical contract/owner disposition; it remains an unresolved P1-03 item and this decision does not close the binding. Preserve caller-visible scope and partial, redacted, or unknown lineage; absence of a visible manifest is not proof of no lineage.
- `media.speech.transcription.file`: add required timestamp mode and speaker-diarization fields; retain the optional language hint without converting absence into automatic language selection. Preserve exact audio artifact/version, purpose, consent, and all rights evidence references. Resolve retention, processing location, and current consent only from trusted owner context; never stringify a purpose reference or collapse rights arrays. Because P0 permits the qualified profile input to be absent while the current P1 submission requires one, an absent or unqualified profile blocks submission. The P0-optional/P1-required branch remains unresolved until an exact authoritative profile-resolver contract is defined or an owner-approved P0 correction changes optionality; this decision approves neither. Success maps only to the owner-issued transcription job/admission observation, never to transcript completion.

The finite P1-03 tests for these bindings explicitly cover: upload/import/output-register 1 GiB boundary and above-bound rejection; digest normalization and mismatch; import source-union exclusivity, authoritative metadata mismatch, and each conditional success output omitted without a receipt; upload/resume missing bytes, foreign/stale authority, and inspect-before-retry after lost acknowledgement; derive tagged-source preservation, unsupported size, and queued acceptance without artifact registration; output-register missing/mismatched lineage binding, source-free versus derived origin, digest mismatch, and paired project/CAS fields; job-submit descriptor-only rejection, exact operation/version/target fields, same idempotency key with changed payload, caller-supplied fingerprint rejection, and acceptance without dispatch/completion; provenance branch exclusivity, execution-reference non-coercion, and partial/redacted/unknown results; transcription missing/unqualified profile, required timestamps/diarization, absent language not becoming automatic selection, rights-array preservation, and admission not represented as transcription completion. P1-03 remains open until the execution-reference provenance and optional-profile transcription branches have exact owner dispositions, the two 1 GiB/2 GiB conflicts are explicitly tracked, and all applicable tests pass. These corrections do not change PDP-0, invent an endpoint, widen a wire limit, admit a runtime, accept PDP-1, or create Lifecycle/release evidence.

### PXD-147 — Refresh stale capability-output adjudication projections from current P0

Under the user's delegated authority, after independent review of the current P0 source, refresh only the stale `ownerCapabilityLeafAdjudication.records[].outputArtifactTypes` snapshots in `.product-experience/pdp-0-product-truth/capability-leaf-review.yaml` so each exactly matches the same capability's current `.product-experience/pdp-0-product-truth/capabilities.yaml#capabilities/@id=<capabilityId>/outputArtifactTypes`, preserving source order. This is a projection correction for 25 records; the current P0 capability output list remains authoritative. Do not change P0 output meanings, acceptance or runtime status, the other adjudication fields, or the separate trust-reconstruction records. The correction does not promote any implementation, qualification, runtime, or phase acceptance. Verify exact population equality and rerun the affected P0/P1 development tests before refreshing phase evidence.

### PXD-148 — Align P1 maximum input-slot bounds with exact P0 slots

Under the user's delegated authority, after independent source review, set the P1 `maximumInputSlots` values to the number of slots declared by the referenced P0 capability definitions: `media.artifact.derive` 2→4, `media.artifact.output.register` 2→8, `media.artifact.share` 2→3, and `media.speech.transcription.speaker.identify-authorized` 2→3. The bound counts typed request slots, including an optional slot when supplied. Preserve all P0 slot order, requiredness, alternatives and types. Leave byte, aggregate-size, output, concurrency and execution-admission limits unchanged. These corrections remove a P1 bound contradiction; they do not widen transport payload byte limits, imply runtime support, or accept PDP-1.

### PXD-149 — Refresh P0 capability input adjudication projections from current source

After independent review of current P0 source, refresh only `ownerCapabilityLeafAdjudication.records[].inputArtifactTypes` in `.product-experience/pdp-0-product-truth/capability-leaf-review.yaml` for the 42 records that differed, so every ordered list exactly matches its corresponding current `capabilities.yaml` source list. This includes 41 stale/missing source labels and removal of the stale extra input on `media.project.create`. Keep the distinct trust-reconstruction records and all other adjudication fields unchanged. This is a projection refresh only; it does not approve P0 source edits, close P0-010, complete P1, or admit a runtime.


### PXD-150 — Preserve transcription parameter and governance meaning; exclude generic job submission

Under the user's delegated authority, after independent review of the exact P0 capability inputs, the P1 transcription request/result contract, and the job-submit applicability rules, resolve the transcription-specific P1-03 issues identified under PXD-146 as follows:

- The dedicated `media.operation.transcription-submission` request must require the P0 `timestamps` enum and `speakerDiarization` boolean on `SUBMIT_OR_REPLAY`. Both values retain their declared JSON types and exact values in the canonical request fingerprint. The optional `languageHint` remains a redundant confirmation only and cannot select or infer language intent.
- Preserve the P0 `purposeRef` value and complete ordered `rightsEvidenceRefs` array as distinct typed request fields. Do not stringify the purpose reference or collapse the rights array. Preserve optional `consentRef`, `retentionPolicyRef`, and `policyDecisionRef` when supplied. Missing policy references and processing location may be filled only by the trusted current policy/profile owner; explicit null means only that current authoritative policy says consent is not required. The normalized resolved values are retained in the exact submit snapshot and fingerprint. Caller-provided locators are not evidence or grants.
- The P0 optional profile/language slot remains optional in the source definition. If it is absent, incomplete, stale, or unqualified for the exact audio version, purpose, processing location, and language intent, the binding returns `UNSUPPORTED_PROFILE` before construction of the operation request, job, receipt, or dispatch. It does not default, infer, or map absence to `AUTO_REQUESTED`. A supplied profile requires exact profile ID, version, configuration digest, and current qualification.
- A successful direct transcription submission maps only to the exact owner-issued job/admission observation required by P0. Transcript content, recognition evidence, and completion remain conditional later observations and are never fabricated by submission acknowledgment. Definitive pre-dispatch refusal, same-key conflict, and ambiguous `UNKNOWN_OUTCOME` remain distinct; ambiguous outcomes require read-only reconciliation of the same request identity and never authorize blind resubmission.
- Set the `media.speech.transcription.file` capability binding's generic `media.operation.job.submit.v1` disposition to `NOT_SUBMITTABLE_SPECIALIZED_REQUEST_SEMANTICS`. Its dedicated `SUBMIT_OR_REPLAY`/`RECONCILE` modes, request identity/fingerprint, atomic receipt, and unknown-outcome rules cannot be represented by generic queued-job admission.

These corrections close only the named P1 logical request, result, and applicability semantics. They do not change the P0 optional slot, authorize runtime/provider admission, claim transcript production or qualification, or accept any PDP phase. PDP-2 and PDP-3 consumer projections are reconciled after the P1 source contract is frozen.


### PXD-151 — Align four artifact wire byte maxima with P0 owner bounds

Under the user's delegated authority, after an independent audit of the exact P0 owner bounds and selected P1 request-schema references, supersede only the four PXD-146 instructions to retain a 1 GiB request maximum. Set the canonical P1 wire maxima for upload `expectedSizeBytes`, admitted import `expectedByteLength`, derive `output.maximumBytes`, and output registration `byteLength` to 2,147,483,648 bytes, matching their P0 owner bounds. Keep the 65,536-byte `maximumRequestBytes` limit unchanged. Do not change P0 bounds, infer service capacity, claim runtime admission, or interpret this definition ceiling as deployment/provider qualification.

**Addendum:** The independent audit also found three shared payload-schema fields that express the same artifact ceiling. Set `/payload/declaredByteLength` in `media.typed-input.declared-content-metadata-and-purpose` and `/expectedByteLength` in each of `media.typed-output.stable-uploadid-and-owner-acknowledged-transfer-state` and `media.typed-output.same-uploadid-and-authoritative-transfer-state` to 2,147,483,648 bytes. This extends the PXD-151 schema reconciliation only: preserve the 65,536-byte request-body limit and the generic job-submit `resourceBudget` input/output artifact limits of 1 GiB. It does not establish runtime or provider capacity or qualification.


### PXD-152 — Accept the caller-scoped execution-reference lineage contract

The route owner confirmed ownership of this route and delegated definition and acceptance of its logical contract after review. Following independent internal review of the P0 input, canonical identity records, and P1 request/result schema, accept the following definition-only behavior for the `execution-reference` branch of `media.provenance.source-lineage.inspect`:

- Treat `reference` as an exact opaque lookup key. The route's authoritative lookup is scoped to the authenticated tenant and current principal. If that exact key resolves, it must map to exactly one owner-defined canonical execution identity: `ProcessingJob` (`tenantId + jobId`) or `JobAttempt` (`tenantId + jobId + attemptId`). Do not parse, guess, or coerce the reference into either identity. The mapping mechanism and transport route are not specified by this logical contract.
- A missing, ambiguous, stale, foreign-scope, or wrong-kind mapping returns semantic `UNKNOWN` as a completed `SUCCEEDED` read with `resolutionDisposition: UNKNOWN` and the generic `UNRESOLVED_OR_NOT_VISIBLE` reason. Bind the exact tagged request and opaque reference, but include no resolved identity, artifact-version identity, manifest, or lineage; do not disclose global existence or absence. This semantic result is distinct from transport `UNKNOWN_OUTCOME`. A resolved result binds the exact tagged request and opaque reference to exactly one resolved identity and omits `subjectArtifactVersionId`; each returned manifest is independently checked for current caller visibility, and partial or redacted lineage remains explicit.
- `MediaRun` is excluded from this result allowlist while its detailed domain-object record remains pending owner review. This exclusion does not change its separate identity record or accept its broader object definition.
- The operation remains a read-only query. This decision defines no endpoint, storage implementation, dispatch behavior, runtime availability, or transport support. Runtime and transport remain `NOT_ADMITTED`.

This supersedes only PXD-146's pending route-owner decision for the execution-reference branch. All other PXD-146 provisions remain subject to the later scoped corrections in PXD-150 and PXD-151. The accepted logical definition does not claim that a route implementation, persistence mapping, runtime, or provider exists.

**PXD-152 schema-enforcement addendum.** The owner wire schema now requires every `REJECTED` provenance result to carry its exact tagged `requestSubject` and an error. `NOT_FOUND_IN_CALLER_SCOPE` remains available for the artifact-version branch only; it is invalid for an execution-reference request, whose unresolved result remains the `SUCCEEDED` semantic `UNKNOWN` form above. `ACCESS_DENIED`, `INVALID_REQUEST`, and `UNAVAILABLE` remain distinct rejection reasons. This addendum only tightens the logical result schema and does not admit transport or runtime, which remain `NOT_ADMITTED`.

### PXD-153 — Reopen only the upload declared-byte-length minimum

After review of the P0 `media.artifact.upload` parameter definition against the accepted P1 `begin-upload` request contract, change only `.product-experience/pdp-0-product-truth/capabilities.yaml#capabilities/@id=media.artifact.upload/ownerDefinition/parameterSchema/properties/declaredByteLength.minimum` from `0` to `1`. P1 requires positive `expectedSizeBytes` in the `begin-upload` request, and its source-bounded contract explicitly requires a positive expected size. P0 `emptyDisposition: NOT_EMPTY` remains; the maximum stays 2,147,483,648 bytes.

This decision supersedes only PXD-142's historical interpretation of this scalar minimum. Preserve the PXD-142 review and its old source hash as historical evidence; PXD-153's separate current-source review pins the new capability bytes and exact P0/P1 field references. The change does not modify any other P0 semantic field, P1 maximum/request-body limit, or runtime, provider, qualification, or admission boundary. At the time of the PXD-153 decision, focused regression and phase-gate verification remained pending; the later development-verification addendum below records their outcome.

#### PXD-153 development-verification addendum

The final finite PDP-0 reporter run on the current source cut passes P0-01 through P0-08 and records `DEV_COMPLETE`: P0-01 22/22, P0-02 11/11, P0-03 50 passed with 10 historical skips, P0-04 5/5, P0-05 8/8, P0-06 10/10, P0-07 8/8, and P0-08 96/96. The PXD-153 focused regression passes 1/1. The current-source review at `docs/implementation/verification/pdp-38/p0-upload-byte-length-minimum-current-source-review.json` records the bounded correction and suite counts; `direct-definition-criteria-review.json` holds refreshed PXD-153 current-source pins, while PXD-142 pins remain historical. The phase status is recorded in `docs/implementation/pdp-0-phase-dev-status.json`. This is development verification only and does not establish independent P0-010 acceptance, task acceptance, runtime/provider admission, qualification, or Lifecycle evidence. PDP-1 remains active and requires its own current-source task gates before any P1 completion claim.

### PXD-154 — Define only the supported syntax for opaque owner-action references

Under the user's delegated Media source-definition authority, after independent review of the three rights-evidence request fields and the render destination-option field, define their supported wire syntax as a non-empty opaque string. Apply `type: string` and `minLength: 1` to each `evidenceRefs[]` item in `media.operation.action.apply-authorized-rights-restriction`, `media.operation.action.record-authorized-attestation`, and `media.operation.action.request-rights-review`, and to each `destinationOptions[]` item in `media.operation.action.submit-render`. Preserve the existing array cardinalities: one to 32 evidence references and zero to eight destination options. Add no URI, prefix, character-class, uniqueness, or maximum-length rule because the owner source does not define one.

The opaque value is a lookup reference only. It does not establish that evidence exists, is authoritative, current, applicable, or accepted; nor does a destination profile reference establish authorization or availability. Resolution and effect authority remain with the designated owner. Keep `operations.yaml` scalar-map and scalar-record validators identical. Reconcile the existing `iana-media-type` scalar-record projection to its already-declared canonical validator without changing its `3` to `127` character bounds or media-type grammar.

These definitions authorize only the exact source schemas, validator projections, and positive/negative development tests. They do not add provider/runtime support, operation admission, production effect, independent acceptance, or Lifecycle evidence.


### PXD-155 — Bind retry eligibility only to retry dispatch

Under the user's delegated Media source-definition authority (“I own but you define them properly and accept appropriately”), and after independent review by the P1 transition audit and full mapping review, define the retry guard within this bounded scope:

- Keep `retryBudgetAvailable` in `transition-guard-contracts.yaml` as a synthetic `DEFINITION_MODEL_INPUT` for pure evaluator fixtures only. The fixture value is not source evidence or runtime authority.
- Define its normative `BOUNDED_CHECK_OBSERVATION` meaning from the existing `operations.yaml#ownerTypedObservationContracts/records/@id=media.observation-contract.retry-policy-current-read.v1`. The owner-defined read binds authenticated tenant and principal context, exact job and prior attempt, current read authority and expected read version, exact job and attempt versions, and retry policy version. Eligibility requires `retryability: RETRYABLE`, outcome class `DEFINITIVE_NO_EFFECT` or `DEFINITIVE_RETRYABLE_FAILURE`, and `retriesRemaining > 0`. Missing, stale, foreign-scope, malformed, mismatched, or unknown inputs deny eligibility.
- On `media-job/T03`, require positive retry eligibility only for `RETRY_PENDING -> RUNNING`. `RETRY_PENDING -> CANCELLED`, `FAILED`, and `OUTCOME_UNKNOWN` use their exact current target-state observations without a retry-budget predicate. A cancellation observation is not a cancel command; `FAILED` requires an exact terminal failure observation; `OUTCOME_UNKNOWN` remains unresolved and never authorizes replay.

Evidence includes PXD-035's withheld retry-eligibility rule, the exact retry observation contract and `media.operation.action.inspect-job-retry-policy` definition in `operations.yaml`, the T03 source transitions and state meanings, and the reviewed transition-guard/evaluator population. Independent reviewers confirmed the distinction between synthetic evaluator inputs and owner source observations, and the need for edge-specific guards. This decision creates no endpoint, runtime producer or read, operation dispatch, persisted transition effect, attempt reservation, provider proof, or retry execution binding. Runtime admission remains `NOT_ADMITTED`; broader state effects remain unchanged.

### PXD-156 — Condition event delivery targets on accepted reconciliation contract

Under the user's delegated Media source-definition authority, after the independent PDP-1 event-delivery audit, qualify the nine `ownerEventContracts.records[*].durability.delivery` statements in `.product-experience/pdp-1-domain-data/events.yaml` as a conditional at-least-once design target only after the published Shared Event Plane contract permits safe reconciliation. Preserve consumer deduplication for duplicate observations, but state explicitly that there is no current delivery guarantee.

The correction follows the same source's `ownerEventContracts.deliveryProtocol`: the dependency remains `NOT_ADMITTED`, external owner reconciliation remains `PENDING_SHARED_CONTRACT_RECONCILIATION`, and ambiguous append outcomes remain `UNKNOWN`; automatic append retry is forbidden until the published dependency contract permits safe replay. The existing append/lookup tests and independent review found the prior per-event at-least-once wording unconditional and inconsistent with those shared boundaries. The focused regression checks all nine event records against the conditional wording, pending dependency status, and no-blind-retry rule.

This decision changes only the Media-owned design wording and its regression. It does not change the external Event Plane contract or its owner disposition, establish an outbox or consumer delivery, claim any runtime behavior or delivery guarantee, permit automatic append retries, or admit/qualify the dependency.


### PXD-157 — Reconcile job-submit preservation policy with the canonical typed input

Under the user's delegated Media source-definition authority, and after review of the P3 J-08 adapter's exact selected-operation schemas, reopen only the PDP-1 `media.operation.job.submit.v1` request-schema branch `definitions.typedInputs.preservation-and-enhancement-policy`. The P1 `inputPayloadSchemas/@id=media.typed-input.preservation-and-enhancement-policy/schema` requires explicit `preservationDisposition`, `enhancementDisposition`, `purposeRef`, and non-empty unique `rightsEvidenceRefs`; the job-submit wrapper previously rejected the two disposition fields and had no `enhancementDecisionRef`, so its `additionalProperties: false` contradicted the canonical type and caused a valid J-08 target request to fail before exact target-schema validation. Independent review also found the stale wrapper accepted two fields absent from the canonical closed schema and permitted duplicate rights references.

Align the wrapper exactly with the canonical closed type, including its four required fields, exact enums, non-empty unique rights references, optional consent and enhancement-decision references, and conditional requirement for both references when `enhancementDisposition` is `AUTHORIZED_ENHANCEMENT`. Keep unknown and noncanonical fields rejected; add positive/negative schema regression coverage. This change only repairs the duplicate PDP-1 wrapper projection so it can carry the existing canonical typed input; it creates no new policy, default, operation, endpoint, runtime support, admission, or provider qualification. PDP-1's prior phase handoff is reopened only for this exact request-schema identity and its affected tests, then must be re-gated and re-frozen before PDP-3 resumes consuming it.

**Verification addendum — 2026-10-11:** The corrected wrapper and its selected-target mapping regression passed the full PDP-1 development gate. All 11 criteria passed with 330/330 assertions, zero skips, a stable source cut (`changedDuringVerification: []`), and no outstanding PDP-1 meaning IDs. The refreshed status is `DEV_COMPLETE`; the canonical domain handoff is frozen for downstream definition work. Runtime and transport admission remain `NOT_ADMITTED`.

### PXD-158 — Reconcile PDP-2 transcription grammar with the frozen P1 request

Under the user's delegated Media source-definition authority, and after independent review of the exact PDP-1 `media.operation.transcription-submission` definition, PXD-150, and the PDP-2 grammar correction, accept the following bounded PDP-2 projection for `boundedTranscriptionSubmissionSlice` and PXD-071:

- Preserve P1's exact `SUBMIT_OR_REPLAY` required fields (`timestamps`, `speakerDiarization`, typed `purposeRef`, and ordered `rightsEvidenceRefs` included), allowed optional locator fields, and separate `RECONCILE` request shape. `processingLocation` is owner-resolved and cannot be caller asserted. Caller-supplied reference locators are not evidence or grants.
- Clarify PXD-150's null wording: wire reference fields are omitted or non-empty strings; JSON `null` from the caller is rejected. A canonical null is produced only by trusted owner resolution and only under each exact P1 field-specific rule. The retained snapshot and v2 fingerprint use the exact effective owner-resolved policy values, not the caller's locator strings, with P1's exact field names and tuple order.
- If the optional P0 profile/language slot is absent, incomplete, stale, or not currently qualified for the exact source and request, return `UNSUPPORTED_PROFILE` before constructing the operation request, logical job, receipt, or dispatch. Never default the slot or reinterpret absence as `AUTO_REQUESTED`.
- Retain P1's current authority checks at effect boundaries, complete-snapshot reconciliation, same-key/full-fingerprint recovery, `UNKNOWN_OUTCOME` handling, and receipt-only acknowledgment. Acknowledgment remains distinct from job state, worker dispatch, recognition completion, and approval.

The decision corrects only the PDP-2 transcription grammar's stale v1 consumer projection and makes the PXD-150/P1 caller-locator versus owner-resolved-value boundary explicit. It does not change P1, widen any PDP-0 capability, accept the PDP-2 phase, or claim API/CLI/SDK/runtime support, provider qualification, independent certification, Lifecycle evidence, or release readiness. PDP-3's J03-2 consumer remains queued until this corrected PDP-2 handoff is frozen.

**Verification addendum — 2026-10-11:** The corrected grammar's focused regression passes 3/3, including negative mutations for omitted P0 parameters, caller-asserted processing location, missing fingerprint-resolution mapping, caller-supplied null, and defaulting an absent profile to `AUTO_REQUESTED`. Independent review approved the exact PDP-1 v2 fields, resolution rules, fingerprint ordering, and pre-construction `UNSUPPORTED_PROFILE` boundary. The refreshed PDP-2 development gate passes all nine criteria with 184/184 assertions, zero skips, a stable source cut (`changedDuringVerification: []`), and no outstanding meaning IDs. The frozen handoff is recorded in `docs/implementation/pdp-2-phase-dev-status.json`; runtime and external qualification remain outside this development decision.

### PXD-159 — Accept the J03-2 PDP-3 transcription submission projection

Under the user's delegated Media product/experience definition authority, and after independent review of the exact PDP-1 `media.operation.transcription-submission` contract, the frozen PDP-2 grammar, the J03-2 journey definition, and its source binding, accept the bounded PDP-3 projection:

- Treat PDP-1 as the normative operation source and preserve its exact `SUBMIT_OR_REPLAY` and `RECONCILE` field sets, allowed fields, branch rejection, owner-resolved policy context, and v2 fingerprint field order and encoding. Caller policy locators are inputs to current owner resolution; they are not grants or values substituted into the fingerprint. Caller-supplied `null` and caller-asserted `processingLocation` are rejected.
- Preserve the canonical context in this exact order: `tenantId`, `principalId`, `delegationRef`, `operationId`, `requestId`, `requestFingerprint`, `sourceArtifactId`, `sourceArtifactVersionId`, `authoritativeSourceContentDigest`, `languageIntent`, `profileId`, `profileVersion`, `profileConfigurationDigest`, `timestamps`, `speakerDiarization`, `purposeRef`, `rightsEvidenceRefs`, `consentRef`, `retentionPolicyRef`, `policyDecisionRef`, `resolvedProcessingLocation`, `submissionReceiptId`, and `jobId`. The source-binding and journey context-preservation lists must match this order and vocabulary. `resolvedProcessingLocation` is an owner value, not a request field; the fingerprint itself retains P1's separately specified tuple order.
- If the optional P0 profile/language slot is absent, incomplete, stale, or not qualified for the exact source/request, return `UNSUPPORTED_PROFILE` before constructing an operation request, job, receipt, or dispatch. Do not infer `AUTO_REQUESTED` from absence.
- Acknowledgment means only a stable submission receipt and logical job identity. It does not establish current job state, provider execution, recognition completion, transcript approval, or publication. Reconciliation reads the same request identity and full fingerprint under separately checked current scoped receipt-read authority; absence, expiry, or unavailability remains `UNKNOWN_OUTCOME`. Replay requires the exact retained request and fresh current effect authority; blind retry and new-key substitution are forbidden.

This decision accepts only the J03-2 source projection and its PDP-1/PDP-2 handoff consistency. It does not reopen or change PDP-1/PDP-2, admit the UI or any transport/runtime path, or establish provider qualification, production availability, Lifecycle evidence, independent certification, release readiness, or overall PDP-3 phase acceptance. Runtime and transport remain `NOT_ADMITTED`.

### PXD-160 — Define the exact J-29 execution/recovery read boundary

Under the user's delegated Media product-semantic ownership of this route, define `media.operation.stream-session.inspect-execution-recovery.v1` as a separate read-only PDP-1 query for the exact `MediaStreamSession` identity in host-attested tenant and principal scope. It is distinct from the execution-reference contract: ProcessingJob/JobAttempt resolution remains governed by that contract, with MediaRun excluded there. The existing `stream-session.inspect` contract remains a session-state query and does not carry session recovery authority; extending it would conflate distinct observations.

The closed request binds the exact session identifier; tenant and principal are trusted host context, never caller-supplied identifiers or response fields. `OBSERVED` includes only the canonical `DEGRADED` session-state reference and its authority/evidence from the same coherent snapshot, as well as current consent and purpose references/revisions, exact current lease version and fencing token, acknowledged and next sequence, an explicit `EXHAUSTIVE_SOURCE_VALIDATED` frame-outcome coverage assertion with an explicit sequence range, per-frame session/sequence references, and remaining reconnect budget. Purpose identity is an `opaque-reference` (maximum 256 characters); `purposeRevision` and `purposeCurrentness` separately establish its current revision. `CURRENT` means only that the referenced consent or purpose revision is current: it does not mean consent is `ACTIVE` or grant permission, and reconnect authority remains a separate guard. Every returned fact binds to the host-attested tenant, current principal, requested session, and the response's single `readVersion`/`observedAt`; any scope or snapshot mismatch yields `UNKNOWN` with no observation fields. The frame range must be the complete source-selected interval of prior session effects requiring reconciliation for this exact snapshot; `EXHAUSTIVE_SOURCE_VALIDATED` alone cannot bless an arbitrary range. Frame references cover every sequence in that interval exactly once and bind to the requested session. Source validation must prove completeness; partial, missing, duplicate, mixed-session, mixed-range, or empty sets yield `UNKNOWN`. The next sequence must be the exact successor of the acknowledged sequence. A zero reconnect budget may be observed as exhausted, but positive budget is required for reconnect eligibility. This query neither binds nor returns ProcessingJob/JobAttempt or MediaRun identities and discloses no cross-scope identifiers or existence.

This contract authorizes observation only. It defines no dispatch, replay, route implementation, transport equivalence, or runtime behavior; owner/runtime admission remains `NOT_ADMITTED`. This accepts only the PDP-1 source definition under delegated route ownership and does not claim endpoint support or execution readiness.

### PXD-161 — Preserve current and stale job-status observations distinctly

Under the user's delegated Media source-definition authority, the `media.owner-action-wire.view-job-status.v1` `OBSERVED` result requires `currentness` with exactly `CURRENT` or `STALE`. `CURRENT` identifies current job and attempt evidence observed by that query. `STALE` identifies retained last-known evidence and must remain labelled stale wherever it is presented. Unavailable or unknown evidence remains on the `UNKNOWN` result path and cannot be represented as an observed success. The wire result variants remain closed.

This clarifies the source recovery meaning already declared as `keep-last-known-state-labelled-stale`; it does not change the action or operation identity, establish an endpoint or runtime freshness source, authorize retry or replay, or grant execution admission. Runtime remains `NOT_ADMITTED`.

Verification: the focused owner action wire-contract suite validates both `CURRENT` and `STALE` observed samples, the `UNKNOWN` branch without observation data, and closed result branches across all 79 records. An independent source review passed the 79-record/158-branch cut. This decision accepts the logical source definition only.

### PXD-162 — Reconcile the J03-2 PDP-3 decision-reference crosswalk

Resolve the downstream cross-reference question recorded in the frozen PDP-2 to PDP-3 handoff for J03-2. The references identify separate points in the accepted source lineage: PDP-2's `boundedTranscriptionSubmissionSlice.journeyDecisionRef` remains PXD-072 as the original decision governing the transcription action/journey definition; the action registry's `reviewDecisionRef` also remains PXD-072 as that action-definition lineage. PDP-3's J03-2 `decisionRef` and `transitionDisposition.decisionRef` use PXD-159, which accepts the exact PDP-3 projection against the frozen PDP-2 grammar and PDP-1 operation contract.

This is a PDP-3 cross-reference reconciliation only. It confirms that the PXD-072 and PXD-159 fields are intentionally distinct lineage/projection references, and requires no edit to the frozen PDP-2 grammar or handoff. Preserve the exact PDP-1 operation binding, receipt-only acknowledgment, and no-transition disposition from PXD-159. Runtime and transport remain `NOT_ADMITTED`; this reconciliation does not constitute PDP-3 phase acceptance, production availability, or deployment evidence.

### PXD-163 — Define the remaining MDC-30 PDP-1 result joins

Under the user's existing delegated Media product/domain-semantic authority and the preauthorized `MEDIA-OWN-EXECUTION` scope, make the bounded internal definitions required by `MDC30-C-03`, `C-04`, `C-16`, `C-22`, `C-25`, and `C-27`. This records delegated AI-assisted Media decisions only. It is not an external rights, identity, provider, integration, or channel-owner acceptance; independent specialist certification; Lifecycle closure; runtime admission; or release approval. The source-current audit `media-discovery-pdp3-mdc30-implementation-progress-2026-10-14-r4.json` identifies the exact 18 affected channel edges. Keep the 61 transport mappings `UNBOUND` and all runtime admission `NOT_ADMITTED`.

- **C03 / J03:** transcription submission receipt is only accepted request identity. A separate exact read must bind the accepted request ID and full request fingerprint, job ID, exact source artifact/version and source digest to a later transcript-version result. A completed job dimension alone is not transcript output. Transcript availability, caption draft edits, immutable caption-version registration, approval, and delivery remain separate; missing, stale, unknown, or mismatched output stays `UNKNOWN` and does not authorize replay.
- **C04 / J04:** preserve explicit user action selection; there is no default speech action. A TTS request binds the selected text/source revision, output language, exact output profile/version/configuration, purpose/use/region/retention, source version, and any speaker/voice source. Current typed rights and consent observations must match that exact scope before synthesis. The existing TTS origin binding remains normative for request fingerprint, request snapshot, output provenance, and separate output-registration receipt. For J04's stated “approved audio” outcome, a current `HUMAN_REVIEW_APPROVAL` observation bound to the exact registered output version is required; synthesis or registration alone is never approval.
- **C16 / J16:** translation and dubbing requests retain the exact source artifact/version and media clock, source/target locale, text/translated-segment version, selected voice/output profile version, request identity/fingerprint, and candidate output reference. An opaque candidate is not an immutable artifact version. Text/timing edits remain session-local drafts; a later explicit version-write creates an immutable caption version. Approval and delivery require their own operations and observations and are not implied by dubbing or version registration. No locale/profile substitution is allowed.
- **C22 / J22:** expose `deliveryRequestFingerprint` in the delivery request result as the exact trusted-host canonical fingerprint used for the validated delivery command payload and exact target identities. Do not derive it from `requestId`, receipt, or the acknowledgement query fingerprint. The ACK query must bind this fingerprint with the exact delivery request ID, artifact version, and destination; only current authoritative destination evidence may establish ACK. Unknown evidence reconciles the same identity and never authorizes blind retry.
- **C25 / J25:** every delegated `resultRef` is a closed typed tuple that resolves to one exact supported operation result and carries that result's query ID, request fingerprint, digest, read version, observation time, and `CURRENT` status. Job state uses the existing seven-dimension typed status read. Output preview/version uses an exact immutable artifact-version read with its source lineage and digest; a locator is not authority. Bounded context preserves tenant/principal, original request identity, delegation, purpose, budget, deadline, and non-recursion. UNKNOWN is sparse and grants no authority.
- **C27 / J27:** job state comes from the exact seven-dimension owner query, distinct from the original submission fingerprint. Availability, rights/license, quality, and resource/cost evidence remain separate candidate-scoped observations; a caller's resource budget is only a ceiling, not current capacity proof. UNKNOWN/stale/mismatched status is read-only and cannot imply failure or permit a resubmit. Fallback requires an explicitly named, versioned alternative, current positive candidate-specific rights/license/quality/resource observations, and a separate explicit confirmation bound to the original job/request snapshot and selected alternative. No automatic chain selection, silent downgrade, or retry follows an unknown outcome.

These choices authorize only the logical source contracts and their negative/recovery tests. Actual owner-issued observations remain unknown until produced by their external authorities. Material PDP-1 meaning is reopened at these exact tasks; run focused validation and publish a new source-current PDP-1 successor before affected PDP-2, then PDP-3 recapture. Do not overwrite historical phase receipts or claim the Discovery barrier until every remaining P3 definition and its gated inspection passes.

### PXD-164 — Bind selected speech commands through the exact action wrapper

Under the existing delegated Media-owned definition authority and PXD-119, reopen only PDP-1 operation owner ID `media.operation.action.request-admitted-speech-operation` for the missing wrapper-to-selected-target mapping identified by MDC30-C-04. Keep `admittedOperationRef` equal to the exact generic action operation named by the action definition. Carry the selected capability operation identity, exact version, request-schema reference, result-schema reference, and typed target request in distinct fields. Resolve exactly one current capability operation record; require a COMMAND target and reject query, ordered-workflow, unknown, ambiguous, recursive, wrapper-self, stale-version, or schema-mismatched targets. The target request is validated against its exact closed target schema before fingerprinting or dispatch.

The generic action result remains only its durable wrapper receipt. The selected target result is a separate result observation bound to the selected operation/version and request identity; neither receipt implies target execution, output registration, or approval. Include the selected target identities, schema references, exact target identities, and canonical nested request in the existing trusted tenant/principal/request-ID idempotency fingerprint. Preserve explicit user selection with no default, the selected target's authority/policy/rights/consent/source/profile/resource guards, and UNKNOWN same-identity reconciliation. This is a source definition only: it admits no target runtime, transport, execution, output, approval, independent acceptance, or Lifecycle closure. P2 and P3 must be rechecked in order after P1 validation.

### PXD-165 — Resolve exact PDP-0 scope for all registered Media surfaces

Under the user's delegated Media source-definition coordination authority, define and validate the current PDP-0 surface denominator against `.product-experience/surface-registry.yaml` and `.product-experience/surfaces/media-physical-topology.v1.json`: 26 physical manifest candidates, 7 compositions (including the repository root), and 21 logical consumers, for 54 identities. Retain all identities in the denominator. One logical consumer is explicitly archived and has no active scope; the remaining 20 require exact PDP-0 scope records. Physical PDP-0 dispositions remain source-declared as 15 applicable, 8 non-applicable support surfaces, and 3 with no implementation admitted; each composition retains its own source-backed authority/direct-meaning disposition.

Bind every active logical consumer to its exact PDP-0 scope in `applications-channels.yaml`, the current topology and the capability/requirement catalog. Resolve channel consumers from exact leaf applicability, gRPC consumers from linked physical capability selections, Recorder consumers from their owner-surface feature profiles and exact capability bindings, and inherited libraries from their linked physical definitions. Treat events as a non-invocation observation channel and the Experience Explorer as non-invocation tooling. The protocol-neutral API consumer scope is definition-only and does not establish an HTTP or gRPC transport.

Keep the generic Web owner partition at exactly 77 applicable and 385 non-applicable leaves, disjoint and complete over all 462 capability leaves. Production Studio is a separate registered logical Web consumer: its 20 exact Recorder-bound capability leaves comprise the generic Web-applicable leaves selected by its profiles plus 15 additional Studio-only leaves explicitly listed in the Web channel's `consumerSpecificApplicability` record. The coordinator made this exact-surface definition selection under user delegation; owner approval remains unclaimed. That consumer-specific scope does not widen generic Web applicability and is not inferred from channel labels. The validator requires the Studio list to be source-backed, unique, drawn from the exact 20 Recorder profile leaves, and linked by the Studio scope record.

The exact-scope validator confirms 20/20 active logical consumer records, resolves their capability and requirement identities, checks parent and physical links, exact channel mappings, inherited-channel traces, explicit N/A dispositions, and complete source membership. Its regression tests reject missing or duplicate surfaces/scopes, malformed mappings, unsupported leaf selections, stale/incomplete Web partitions and changed Studio profile scope.

This decision authorizes PDP-0 definition-scope reconciliation and its source checks only. It does not establish channel admission, interface parity, runtime availability, package publication, license permission, provider or host qualification, PDP-1/2/3 completion, independent acceptance, native closure, Build verification, or Delivery readiness. `ownerApproval` and independent acceptance remain `NOT_CLAIMED`; the next phase remains gated on the native PDP-0 development-completion record.

### PXD-166 — Recheck PDP-0 normative fields after acceptance-case additions

Under the user's delegated Media source-definition coordination authority, the coordinator reviews the current PDP-0 `requirements.yaml` additions against P0-05's constitutional normative-field criterion. The added acceptance cases extend 16 existing requirement-family `acceptanceCases` arrays; the new general `actorBindingRule` inherits the parent requirement's actors and intent and grants no new authority. The existing 32 `MEDIA-CONST-001…032` records continue to resolve all twelve required fields, including each family's exact `acceptanceCases` array for outcome and acceptance criteria. The constitutional statements, field mappings, and acceptance states are unchanged, and human review remains pending.

The focused constitutional completeness, requirement-source-boundary, and policy-authority suites pass 12/12 against the current source. This is a bounded PDP-0 source review of the changed requirements only. It does not create or claim owner approval, independent acceptance, legal/security/specialist certification, implementation, runtime admission, PDP-1 completion, native closure, or Delivery readiness.

### PXD-167 — Reconcile PDP-0 independent QC to current source and exact handoffs

Under the user's delegated Media source-definition coordination authority, recheck the independent meaning-gap QC against current PDP-0 sources and preserve the exact downstream work it identifies. Current source cases resolve the reviewed P0 meanings; qualified legal, rights, scientific, or technical acceptance remains separate wherever a use or claim requires it.

For `AUD-SIM3-010`, bind both `MEDIA-REQ-CAP-SIMULATION-AC-03` and `MEDIA-DECL-P0-AC-034`. AC-03 defines user-supplied agent, economic, and epidemiological models as `UNQUALIFIED` unless applicable independent scientific validation is present, and rejects causal, validated-science, or real-world-truth claims based only on execution or visualization. AC-034 defines stochastic estimates, distribution, seed, sample count, confidence bounds, and rejection of deterministic-truth labeling. Keep typed PRNG/version representation in PDP-1; require qualified scientific validation only before a qualified scientific or real-world claim. This is conditional product intent, not a scientific qualification or external owner approval.

Also bind `AUD-CAP-020` to the exact P0 pre-export redaction clause `MEDIA-REC-P0-AC-058`, `AUD-MOTION-012` to exact data-backed visualization clause `MEDIA-DECL-P0-AC-002`, and `AUD-DIRECT-014` to exact illustrative-versus-observed provenance clause `MEDIA-DECL-P0-AC-053`. Preserve all other current source evidence and record their identified PDP-1, PDP-2, PDP-3, Build, or per-use authority handoffs in each affected crosswalk row.

This review repairs crosswalk evidence and phase handoffs only; it does not reopen completed PDP-0 requirements, authorize implementation, qualify a model or provider, or claim human owner, legal, specialist, independent acceptance, native closure, or Delivery readiness. PDP-0 completion remains determined only by the current native PDP-0 producer and zero remaining PDP-0 definition tasks.

### PXD-168 — Correct six PDP-0 audit mismatches and retain downstream handoffs

Under the user's delegated Media source-definition coordination authority, reconcile `AUD-ASR-012`, `AUD-ASR-010`, `AUD-CAP-014`, `AUD-CAP-007`, `AUD-ASSET-005`, `AUD-ASR-015`, and `AUD-ASSET-018` against their owning PDP-0 requirements and existing capabilities. The current definitions distinguish glossary-guided recognition/correction from punctuation and capitalization; uncertain filler/retake candidates from silence observations; active-speaker multicamera proposals from diarization and committed edits; cue-bound presenter prompts from inferred or absent cue maps; source-anchored transcript-search candidates from verified transcript correctness; and duplicate candidate groups from permission to merge, replace, or delete source artifacts. Unsupported or ambiguous inputs, uncertain matches, missing source links, and unavailable results remain explicit.

These edits define product meaning only. PDP-1 owns exact query, glossary, timebase, cue, and source-link contracts. PDP-2 and PDP-3 own their applicable interaction controls, review flows, and complete user journeys. Matching algorithms, runtime support, qualification, and finality remain unspecified or unclaimed where applicable.

This coordinator decision does not claim human owner approval, independent acceptance, legal/security/scientific certification, implementation, runtime admission, PDP closure, or Delivery readiness. The native PDP-0 producer alone determines source-current development completion.

### PXD-169 — Bound specialized simulation and stochastic reproducibility meaning

Under the user's delegated Media product-definition authority, define the PDP-0 meaning for the five specialized simulation leaves and the stochastic agent-model source without asserting scientific or runtime support:

- Cloth, soft-body, rope, particle, and fluid remain distinct model families. A family-specific qualified output is described only when that exact family and requested dimensions are separately qualified. An illustrative visual fallback is explicitly distinguished from model-backed output and is never a quantitative or scientific-validity claim.
- Agent-based, economic, and epidemiological state models are conditional user-supplied inputs. Execution requires an explicit qualified domain-owner admission of the exact model-family scope; absent or unknown applicability blocks execution. Results remain `UNQUALIFIED` unless applicable independent scientific validation exists, and execution or visualization alone establishes no causal, validated-science, or real-world truth.
- Stochastic meaning records the PRNG algorithm and implementation/version, seed, distribution, sampling conditions, and reproducibility class. Exact replay requires matching determinism inputs; bounded replay states its tolerance; when the declared execution profile cannot support replay, the result is `NON_REPLAYABLE`. PDP-1 owns the typed representation of these values.

This decision resolves the PDP-0 meaning boundary and source audit mapping only. It does not appoint a domain owner, admit a particular model, qualify a solver, validate scientific claims, or grant runtime support. Human owner approval and independent acceptance remain `NOT_CLAIMED`; the current native PDP-0 producer alone determines development completion.

### PXD-170 — Recheck P0 quality joins against the current capability source

After the PDP-0 capability meaning updates in PXD-168 and PXD-169, re-evaluate the existing quality applicability crosswalk against the exact current 462 capability leaves. The additive review must verify that every capability identity still joins exactly once, every quality row's input/output artifact types still equal its canonical capability, all six dimension and sixteen metric dispositions remain present, and measurement/qualification states remain `NOT_EVALUATED`. Preserve PXD-153 and earlier snapshots as historical source cuts.

This review is a current-source join check only. It does not approve quality applicability, change a disposition, establish measurement or calibration, qualify any model/provider, or claim runtime support or owner/independent acceptance. The current native PDP-0 producer remains the only source of development-completion status.

### PXD-171 — Recheck retained capability corrections on the current P0 source

After PXD-168 and PXD-169 changed other PDP-0 capability meanings, re-read the exact corrected subfields previously reviewed under PXD-142 and PXD-153 from the current `capabilities.yaml`. Cover the three PXD-142 typed-input corrections (`media.project.source-asset.attach`, `media.artifact.derive`, and `media.artifact.output.register`), its five optional success-output corrections (`media.artifact.upload`, `media.artifact.upload.resume`, `media.artifact.import`, `media.artifact.inspect`, and `media.speech.transcription.file`), and the PXD-153 positive `media.artifact.upload.declaredByteLength` minimum. The additive record must pin the current whole-file hash and exact reviewed subfield hashes, while confirming that each subfield still equals its scoped predecessor correction.

PXD-142 and PXD-153 artifacts and fingerprints remain historical. This exact-field current-source check does not assert whole-document semantic equivalence, reopen unrelated capability meaning, establish runtime or provider availability, qualify or admit execution, or claim owner/independent acceptance. The native PDP-0 producer remains the only source of development-completion status.

### PXD-172 — Define three remaining PDP-0 speech and keyboard-overlay meanings

Under the user's delegated Media source-definition coordination authority, repair the three PDP-0 meaning gaps identified in the 501-row source audit. `MEDIA-REC-P0-AC-024` now defines mouse and keyboard-activity overlays, masks typed values by default, limits any expressly permitted value display to declared scope and authority, masks sensitive or unclassified values before preview/recording/export, and rejects post-disclosure masking as protection. `MEDIA-REQ-CAP-SPEECH-SYNTHESIS-AC-03` now includes proposed responses to user-provided utterances or context, preserves request/context provenance and the distinction between supplied, quoted, and generated content, and does not imply that voice conditioning verifies or authorizes text. `MEDIA-REQ-CAP-SPEECH-SYNTHESIS-AC-05` defines the PDP-0 purpose and outcome of a user-initiated voice conversation composed from the existing streaming transcription and streaming synthesis leaves, including attribution to the current turn, streaming/completion distinction, interruption/cancellation outcomes, and no implicit project or publication effect.

Update the affected audit rows to cite those exact source clauses and preserve their original imported acceptance text verbatim. When that imported text does not describe the corresponding feature row, label the mismatch as provenance-only; it is not PDP-0 acceptance evidence. Existing P1/P2/P3 state, interaction, and journey details remain with their owning phases. This source-definition review is coordinator-authored under delegated scope and does not claim human owner approval, independent acceptance, legal/security certification, implementation, runtime availability, qualification, PDP closure, or Delivery readiness. The native PDP-0 producer alone determines source-current development completion.

### PXD-173 — Refresh bounded PDP-0 source observations after PXD-172

Re-read the exact PDP-0 targets whose whole-file fingerprints became stale after the current source edits. The refresh preserves every predecessor source/value pin and pending disposition, records the current file and selected-target digests, and does not assert whole-file semantic equivalence, claim parity, acceptance, implementation, runtime availability, qualification, or phase closure. In particular, preserve the historical PXD-139, PXD-108, PXD-130, PXD-142, PXD-153, and 199-row candidate observations; a refreshed fingerprint is not a new adjudication of those claims.

Re-read the exact P0-07 surface and logical-consumer joins against the current registry, topology, channel applicability, capability-leaf review, capabilities, and requirements sources. The review covers the same 20 active logical consumers, the 77-applicable/385-non-applicable generic Web partition, and Studio's 20 Recorder-profile leaves plus 15 consumer-specific additions. It adds no channel admission, runtime support, or PDP-3 journey.

This coordinator-authored source observation only records current bytes and selected target joins under the user's delegated product-definition coordination scope. It does not claim human owner approval, independent acceptance, or permission to perform any runtime or release operation. The native PDP-0 producer alone determines source-current development completion.

### PXD-174 — Define three PDP-0 meanings and reconcile four audit rows

Under the user's delegated Media source-definition coordination authority, make the PDP-0 meanings explicit in `MEDIA-DECL-P0-AC-061`, `MEDIA-REQ-CAP-JOB-AC-03`, and `MEDIA-DECL-P0-AC-040`, then reconcile the existing crosswalk rows `AUD-CLONE-012`, `AUD-ANIM3-010`, `AUD-SIM3-018`, and `AUD-EDU3-012` to exact evidence and stage boundaries. `MEDIA-DECL-P0-AC-007` and `MEDIA-DECL-P0-AC-058` remain supporting existing clauses. The watermark row is a crosswalk-only reconciliation; no watermark or clone-related product definition is changed here.

- `AUD-CLONE-012` is scoped to synthetic-watermark detection and robustness under the declared check and transformation in `MEDIA-REQ-CAP-QUALITY-AC-06`. Watermark stripping/removal is excluded; detection, non-detection, or robustness does not establish authorship, rights, or authenticity. Preserve the imported voice-grant/cloning acceptance text verbatim as provenance-only, not as evidence for this watermark row.
- `AUD-ANIM3-010`: `MEDIA-DECL-P0-AC-007` bounds procedural animation to admitted operators and parameters. `MEDIA-DECL-P0-AC-061` now defines the interactive scene's declared, versioned local gesture/trigger-to-action map: only the mapped action may run, unknown, out-of-scope, and unmapped triggers have no effect, and arbitrary embedded scripts, product credentials, and privileged external effects are rejected. PDP-1 owns typed interaction grammar; PDP-2/PDP-3 own the interface and complete interaction experience.
- `AUD-SIM3-018`: `MEDIA-REQ-CAP-JOB-AC-03` now defines that detachment or interruption does not change job state; cancellation requests and acknowledgements are nonterminal until authoritative stop confirmation; partial results remain bounded and cannot be represented as full success; uncertain outcomes stay `UNKNOWN` until exact authorized reconciliation under the same job identity before a new attempt. `MEDIA-DECL-P0-AC-058` also bounds resources and recovery. PDP-1 owns typed result/partial-result/finality representation; implementation and runtime qualification remain BUILD work.
- `AUD-EDU3-012`: `MEDIA-DECL-P0-AC-040` now admits only exact AEF/USP versions published in the public TutorPutor adapter contract, preserves each artifact's exact historical identity and version, keeps unknown or unlisted versions `NOT_ADMITTED`, rejects private module imports, silent data-contract upgrades, and blanket legacy-support claims, and requires exact owner-issued semantic-parity evidence before replacing or retiring an exact historical version. Published versions and the compatibility contract depend on the external TutorPutor owner. PDP-1/PDP-2/PDP-3 own typed compatibility and consumer experience; golden parity verification remains BUILD work.

This coordinator-authored source review preserves the existing overall crosswalk dispositions and original source audit text. It claims no external owner decision, human owner approval, independent acceptance, implementation, runtime availability, qualification, PDP closure, or Delivery readiness; `ownerApproval` and independent acceptance remain `NOT_CLAIMED`. The native PDP-0 producer alone determines source-current development completion.

### PXD-175 — Refresh bounded PDP-0 observation pins after capability status-header clarification

Refresh only current-source fingerprints in the PXD-170/PXD-171 quality and capability-correction reviews, the PXD-173 successor observation, and the identified additive migration and direct-definition current-source observations to the exact current `capabilities.yaml` bytes. The source change being recorded here is the artifact status-header clarification; the same 462 capability leaf meanings remain in scope. Preserve predecessor pins, selected-target digests, reviewed fields, claim dispositions, and acceptance effects. This is a source-pin refresh only: it performs no semantic re-adjudication and asserts no whole-document semantic equivalence, owner approval, independent acceptance, implementation, qualification, or PDP closure. Owner and independent acceptance remain `NOT_CLAIMED`; the native PDP-0 producer alone determines source-current development completion.

### PXD-176 — Refresh PXD-098 qualification-policy source-currentness pin

The exact diff to `qualification-policy.yaml` is limited to its top-level status field. Reconstructing the prior status line reproduces the PXD-098 observation's previous whole-file SHA-256, while the exact `decisionRules` referent digest remains `e6ac071ed2fc0a1ee8e3906fd831516bd71fb9aadbb14ff58f7139bcff26eb48` with the recorded single index-4 rule unchanged. Refresh the observation's current whole-file pin and the resolver's exact observation/source pins; retain the original PXD-098 `sourcePinSha256`, historical/current referent digests, path delta, and the previous current-source file hash as a predecessor pin. `acceptanceEffect=none`: no semantic review or acceptance is renewed, and no runtime qualification, closure, or downstream work is implied.

### PXD-177 — Define parent-child cancellation meaning in PDP-0

Under the delegated Media product-definition scope for this bounded correction, extend the existing `MEDIA-REQ-CAP-JOB-AC-03` meaning: parent cancellation stops admission and dispatch of new child work and requests cancellation of active children. The parent remains pending or `UNKNOWN` until authoritative evidence resolves each child's effect outcome. Preserve the existing distinctions for watcher detachment, nonterminal cancellation requests or acknowledgements, bounded partial results, exact authorized reconciliation, and retry under the same job identity. Reject continued child dispatch after parent cancellation, treating a request or acknowledgement as terminal cancellation or proof that child effects stopped, and retry before same-identity reconciliation.

The source task is `docs/migration/expert-reviewed-master-plan.md:850` (commit `e62514f94c45a4ecbc438d26298bf82b6a6f3d69`): parent cancellation stops new claims/dispatch, requests cancellation of active children, and retains truthful uncertainty until child effect outcomes are confirmed. PDP-1 owns the operational ordering and typed evidence detail at `.product-experience/pdp-1-domain-data/operations.yaml#individualOperationContracts/records/@id=media.operation-slice.cancel-job/ownerDefinition/childCancellationRule`, including the current attempt/fence and authority for each active child, exact child job identities/versions, authoritative stop/finality evidence, and parent pending/unknown while any child effect may remain active or unresolved. Refresh only the affected source observation/pins after the definition change; that refresh is not semantic acceptance.

This is a PDP-0 source definition and focused source-level negative-check update only. It does not claim owner or independent acceptance, runtime behavior, qualification, PDP closure, or Delivery readiness. The native PDP-0 producer alone determines source-current development completion.

### PXD-178 — Recheck P0-05 and P0-07 mappings after PXD-174 and PXD-177

Under the delegated Media product-definition coordination scope, recheck the direct PDP-0 P0-05 and P0-07 definitions against the current requirement source after the material clauses in PXD-174 and PXD-177. For P0-05, all 32 unique constitutional identities still resolve all 12 required normative fields. Each `outcome` and `acceptanceCriteria` binding continues to reference the full acceptance-case array for its canonical requirement family. The updated `MEDIA-REQ-CAP-JOB-AC-03` array is included through `MEDIA-CONST-010`, `MEDIA-CONST-013`, and `MEDIA-CONST-023`; constitutional identities, field mappings, statements, and human-review acceptance states are unchanged. The PXD-174 declarations `MEDIA-DECL-P0-AC-061` and `MEDIA-DECL-P0-AC-040` remain in their PDP-0 source and audit scopes without replacing constitutional mappings.

For P0-07, the current source join still resolves all 20 active logical consumers across the unchanged 462 capability leaves. The generic Web partition remains 77 applicable and 385 non-applicable leaves; Studio retains 20 Recorder-profile leaves and 15 source-backed consumer-specific additions. PXD-174 and PXD-177 change no root requirement identities, capability-to-requirement identity joins, consumer mappings, or applicability partitions. The source denominator remains 26 physical candidates, 7 compositions, 21 logical consumers (including one archived), and 54 total identities, with 15 applicable physical PDP-0 leaves, 8 explicit support-N/A leaves, and 3 physical leaves with implementation not admitted.

The bounded checks passed: P0-05's mapping and semantic bundle reported 38/38 tests; the P0-07 denominator and feature/channel checks reported 14/14 and 2/2. This coordinator-authored current-source recheck records definition mappings only. It does not claim human owner acceptance, independent acceptance, channel/runtime admission, downstream PDP acceptance, implementation, qualification, closure, or Delivery readiness; those remain separate. The native PDP-0 producer alone determines source-current development completion.

### PXD-179 — Clarify the remaining parent-cancellation migration gap

After PXD-177 authored the bounded parent-child cancellation meaning in the current `MEDIA-REQ-CAP-JOB-AC-03` clause and PXD-173 refreshed its selected current-source binding, the `materialGap` text for `MPSEM-0376-C003` still stated that the bounded definition needed to be authored. Correct only that stale explanation: the current PDP-0 definition is authored, while claim-specific semantic parity with the imported source remains unverified. Preserve the historical source text and target digest, `CLAIM_SPECIFIC_PARITY_NOT_YET_VERIFIED`, the pending current-source observation, and the no-promotion/no-acceptance boundary. PDP-1 continues to own the typed child identities, ordering, and authoritative outcome evidence. This consistency correction makes no new semantic-parity or owner/independent acceptance decision and does not imply implementation, qualification, or closure.

### PXD-180 — Refresh P0-07 source currentness after phase-validator wiring changes

Under the user's delegated Media product-definition coordination scope, review the current diff to `scripts/report-media-pdp-readiness.mjs` because the prior P0-07 current-source review pinned that file. The changes add PDP-2 GUI and machine-interface suites, extend PDP-1 verification inputs, register phase-specific source roots, and correct the PDP-2 composition-rule census from 42 to the 43 rules present in its authoritative source. The P0-07 suite and native predicate remain unchanged: they still require the 462-leaf channel/profile applicability partition, all 15 feature-review dimensions, source-backed requirement decisions, and a passing P0-07 suite. The additions do not change any P0-07 feature, requirement, consumer, or channel/profile meaning.

Rebind the P0-07 current-source review to the exact current validator bytes and preserve PXD-178's source cut as historical. This is a no-effect verifier/source-currentness review only. It does not reopen or alter PDP-0 definitions, claim human owner approval or independent acceptance, or imply runtime admission, qualification, downstream completion, closure, or Delivery readiness. The native PDP-0 producer alone determines current-source development completion.

### PXD-181 — Recheck PDP-0 scope after the Explorer PDP-2 applicability correction

Under the delegated Media product-definition coordination scope, review the exact physical-topology change that binds `media.physical.apps-media-experience-explorer` to the PDP-2 GUI workbench contract. The change is confined to that physical identity's PDP-2 disposition (`NOT_APPLICABLE` to `GUI_TOOLING_CONSUMER`). Its PDP-0 disposition remains `NO_IMPLEMENTATION_ADMITTED`, with the same explicit support-only rationale and no direct capability, requirement, or intent references. No surface identity was added or removed; the source-authoritative denominator remains 26 physical candidates, 7 compositions, 21 logical consumers, and 54 identities. All 20 active logical PDP-0 scopes and the 15/8/3 physical applicability split remain unchanged.

The P0-07 feature, requirement, consumer, and channel/profile applicability definitions and native acceptance predicate are unchanged. Rebind its current-source review to the exact current topology, readiness reporter, PDP-0 authorities, and focused test fingerprints; preserve PXD-180 and earlier reviews as history. The full native PDP-0 gate is rerun after this source-pin refresh.

This coordinator-authored no-effect source review does not claim human owner approval, independent acceptance, runtime admission, implementation qualification, PDP closure, or Delivery readiness. Owner approval remains `NOT_CLAIMED`; the native PDP-0 producer alone determines source-current development completion.

### PXD-182 — Reconcile the complete 501-row PDP-0 feature audit to current definitions and exact owner scopes

Under the user's explicit campaign delegation, review and reconcile all 428 original and 73 third-pass feature IDs in the attached 501-item audit against current PDP-0 product meaning. Preserve each exact source ID, source text, acceptance-family text, source anchor, and proposed surface. The four source-proposed definition scopes are `media.surface.recorder-orchestrator` (104 rows), `media.surface.capture-adapters` (28), `media.surface.production-studio` (346), and `media.surface.interactive-demo-player` (23). Every row now resolves to its exact registry surface and `logicalConsumerPdp0Scope` record. This is definition-scope attribution only; it does not admit a runtime, interface, executable, license, qualification, or external owner acceptance.

The coordinator's source reconciliation records 499 `BOUND_EXISTING` rows and two `POST_PDP_IMPLEMENTATION_ONLY` rows (`AUD-CROSS3-007` single-writer/migration controls and `AUD-OPS-020` reproducible build snapshots). It records zero unreviewed IDs, zero PDP-0 meaning gaps after the authored current cases, zero explicit N/A dispositions, and zero external-owner blockers. The six feature-specific current acceptance bindings are `AUD-SPEC-013` → `MEDIA-REQ-CAP-DELIVER-AC-03`, `AUD-SPEC-019` → `MEDIA-REQ-CAP-QUALITY-AC-09`, `AUD-SPEC-020` → `MEDIA-REQ-CAP-PROFILE-AC-03`, `AUD-TTS-011` → `MEDIA-REQ-CAP-SPEECH-SYNTHESIS-AC-06`, `AUD-TTS-013` → `MEDIA-REQ-CAP-SPEECH-SYNTHESIS-AC-07`, and `AUD-DUB-002` → `MEDIA-REQ-CAP-SPEECH-TRANSCRIPTION-AC-06`. Other row-level exact evidence and phase-owned handoffs are recorded in the source crosswalk.

In particular, `AUD-SIM3-009` maps only to the exact enumerated current model-family leaves and the family-specific qualification/illustrative-fallback boundary; no scientific validity or solver qualification is claimed. `AUD-SIM3-010` retains its existing bounded model meaning behind qualified domain-owner admission and its separate scientific-validation handoff. `AUD-INTER-005`, `AUD-TRUST-016`, and `AUD-ANIM3-016` now bind their exact sandbox/action, redaction, and editable interchange product boundaries without claiming CSP, OTel, codec, or round-trip qualification.

This is coordinator-authored source-definition review under the user's delegation. Subagent findings were review recommendations, not independent acceptance or human owner signoff. The exact source acceptance-family text remains preserved as provenance; mismatched family-level text is not silently promoted into per-feature acceptance. Owner approval remains `NOT_CLAIMED`; no legal, clinical, security, scientific, licensing, platform, independent-review, implementation, qualification, closure, or Delivery approval is fabricated. The native PDP-0 producer and current source-bound status record remain the only development-completion gate.

### PXD-183 — Refresh PDP-0 migration source observations after PXD-182

Under the user's delegated Media source-definition coordination scope, record the current whole-file `requirements.yaml` digest for the affected PDP-0 migration observations after PXD-182 added six feature-specific acceptance cases. Add a successor to the PXD-173 observations for only the exact PDP-0 requirement-source bindings whose selected target bytes remain unchanged. Preserve the original PXD-139 material review, all PXD-173 source and target pins, and each predecessor digest. Do not refresh PDP-1 material or unrelated PDP-0 sources.

This is an additive source-currentness observation only. It does not assert whole-file or semantic equivalence, claim parity, owner or independent acceptance, runtime admission, implementation, qualification, or closure. The source observations remain pending coordinator material review, and the native PDP-0 producer alone determines current-source development completion.

### PXD-184 — Refresh PDP-0 audit crosswalk input fingerprints after PXD-183

Under the user's delegated Media product-definition coordination scope, refresh the PDP-0 audit crosswalk's exact-byte source fingerprints for the PXD-183 decision entry, the current PDP-0 migration candidate observations, and the source-currentness test that guards those observations. Preserve the full 501-row reconciliation, all source IDs, exact source text and anchors, dispositions, and owner-scope bindings. Revalidate the crosswalk against its exact audit, PDP-0 definitions, registered surfaces, and consumer scopes.

This is a no-effect current-source review of the PDP-0 audit crosswalk and its source cut. It changes no audit disposition, product meaning, owner proposal, applicability, PDP-1/2/3 definition, implementation, or acceptance status. Owner approval and independent acceptance remain `NOT_CLAIMED`; no runtime admission, qualification, closure, or Delivery readiness is inferred. The native PDP-0 producer alone determines current-source development completion.

### PXD-185 — Define the AUD-SPEC-020 PDP-0 campaign extension and refresh migration observations

Under the user's direct delegation to coordinate Media PDP-0–3 definition work, include the original `AUD-SPEC-020` feature in the declared 501-target Discovery campaign as a separately identified PDP-0 definition proposal. Preserve its exact source ID, text, acceptance-family text and owner-surface proposal. Keep the historical canonical owner denominators at 462 capability leaves, 38 requirement families, 19 intents and 462 leaf adjudications; record the additional rule-management proposal only in `campaign-extensions.yaml` and do not add it to those ledgers.

Define rule management as authoring, inspecting, validating or requesting reuse of one exact scoped rule-set version. Preserve prior versions; distinguish candidate, validation observation and candidate operation plan from approval, execution and measured result; require a separate request and admission for every affected media operation; and fail explicitly for invalid, stale, denied, unsupported, unavailable or unknown inputs without partial effects. Bind the audit's compile acceptance to an equivalent normalized semantic graph and stable fingerprint for repeated compilation of the same authorized inputs, with no effects for invalid or unauthorized inputs. The graph and fingerprint are typed outputs; their encoding and algorithm belong to PDP-1.

Record eight proposed applicable channels (`web`, `api`, `embedded`, `http-api`, `grpc-api`, `sdk`, `cli` and `product-integration`), archived-only legacy desktop as not applicable, and agent/event as not applicable because this proposal defines no invocation semantics there. These are definition-scope proposals only. The record leaves owner approval and independent acceptance `NOT_CLAIMED`, implementation and runtime `UNKNOWN`, qualification `NOT_EVALUATED`, and execution admission `NOT_ADMITTED`. The source-bound validation map covers each source validation dimension and records agent parity as justified N/A.

Keep the typed graph, fingerprint format and public operation/data contract in the PDP-1 handoff; accessible authoring, inspection and validation controls in PDP-2; and the complete author/validate/reuse and recovery journey in PDP-3. Those are downstream definition handoffs, not remaining PDP-0 work. The campaign surface denominator remains 26 physical candidates, 7 compositions and 21 logical consumers (54 identities; 20 active logical consumers and one archived consumer).

Also add the exact-current-source migration successor `pdp0-migration-current-source-successor-pxd185.json` for the 23 affected PDP-0 requirement observations after their source bytes changed. Preserve PXD-183 and all predecessor hashes as history; re-read only the selected target values and pin the current whole-file digest. This observation asserts neither semantic equivalence nor claim parity and has no acceptance effect.

This decision records delegated source definition and scope only. It does not claim human owner acceptance, independent acceptance, legal/security/scientific certification, implementation, qualification, native phase closure, or Delivery readiness. The native PDP-0 producer alone establishes source-current `DEV_COMPLETE` after all current criteria pass.

### PXD-186 — Review the current PDP-0 audit bindings and phase-owned handoffs

Under the user's explicit delegation to coordinate Media PDP-0–3 definition work, review the current 501-row PDP-0 audit crosswalk after PXD-185. Preserve all 428 original and 73 third-pass source IDs, exact feature text, acceptance-family provenance, proposed owner-surface scopes, and the 501-row denominator. Keep 462 canonical capability leaves, 38 canonical requirement families, 19 intents, and 462 leaf adjudications unchanged. Retain 499 `BOUND_EXISTING` and two `POST_PDP_IMPLEMENTATION_ONLY` rows (`AUD-CROSS3-007` and `AUD-OPS-020`), with zero unresolved PDP-0 audit rows. Preserve mismatched imported acceptance-family text as provenance; do not promote it into per-feature acceptance.

Review the four current feature-specific bindings and their phase ownership: `AUD-SPEC-013` remains bound to `MEDIA-REQ-CAP-DELIVER-AC-03`, with selection/preview interface work handed to PDP-2 and full variant planning/delivery experience to PDP-3; `AUD-SPEC-019` binds the exact `media.quality.rank` capability and its trust adjudication to `MEDIA-REQ-CAP-QUALITY-AC-09`, with budget/choice/status interface definition in PDP-2 and compare/select/reselect/unknown journeys in PDP-3; `AUD-SPEC-020` binds only to the separate PXD-185 `media.rules.manage` campaign-extension proposal, its compile-equivalence/fingerprint acceptance and validation map, with typed versioned outputs handed to PDP-1, accessible authoring/inspection controls to PDP-2, and complete author/validate/reuse/recovery journeys to PDP-3; `AUD-DUB-002` remains bound to `MEDIA-REQ-CAP-SPEECH-TRANSCRIPTION-AC-06`, with separate interface and experience handoffs. The proposed AUD-SPEC-020 channels remain proposal-only and do not identify concrete consumer surface IDs; no surface binding, owner applicability decision, or runtime invocation is inferred.

The refreshed migration observation successor pins the current whole-file requirement bytes for its 23 selected PDP-0 observations and preserves predecessor records. This is a material-source observation, not a semantic-equivalence, parity, or acceptance finding. Crosswalk validation covers the exact source IDs, source text, canonical definitions, owner-scope bindings, current requirement references, extension anchors, and phase-local handoffs. AUD-SPEC-020 retains its source-proposed definition-scope link to the existing `media.surface.recorder-orchestrator`; this does not approve that scope or bind the eight proposed channels to concrete consumer surfaces. The `AUD-CLONE-012` imported acceptance-text mismatch remains provenance-only under PXD-172, and its watermark meaning remains scoped only to `MEDIA-REQ-CAP-QUALITY-AC-06` under PXD-174.

This is a coordinator-authored source-definition review under the user's delegation. It does not impersonate a human owner or independent reviewer and does not claim owner acceptance, independent acceptance, specialist certification, implementation, qualification, closure, or Delivery readiness. Owner approval remains `NOT_CLAIMED`; the native PDP-0 producer alone determines source-current development completion.

### PXD-187 — Preserve stable leaf identity and one-to-one crosswalk coverage

Under the user's direct delegation for Media PDP-0 definition coordination, keep the historical §6 crosswalk rule explicit: every named family/operation is represented by one stable capability leaf record or an explicit semantic alias, and all 462 canonical capability leaf IDs map exactly once without reducing the master-plan denominator. The separate AUD-SPEC-020 rules proposal remains additive in `campaign-extensions.yaml` and does not enter the 462-leaf canonical ledger.

This wording preserves stable identity and cardinality while keeping the campaign extension separate. It does not claim that a migration claim has received semantic acceptance, that any owner has accepted the extension, or that the proposed capability is implemented, admitted, qualified, closed, or ready for delivery. Owner acceptance and independent review remain `NOT_CLAIMED`; current PDP-0 development status is determined only by the native phase producer.

### PXD-188 — Resolve AUD-SPEC-020 channel applicability to the current PDP-0 surface topology

Under the user's explicit delegation for Media PDP-0 definition coordination, add a feature-scoped surface resolution to the `AUD-SPEC-020` campaign extension. Preserve the eight proposed channels (`web`, protocol-neutral `api`, `embedded`, `http-api`, `grpc-api`, `sdk`, `cli`, and `product-integration`) and the three scoped non-applicability proposals (archived `legacy-desktop`, and `agent`/`event` because the proposal defines no invocation semantics). Bind each channel row to the exact existing logical consumers, physical candidates, and compositions in `surface-registry.yaml` and `media-physical-topology.v1.json`; retain the 26 physical, 7 composite, 21 logical, and 54 total identity denominators. Add no surface identity.

For this feature, resolve protocol-neutral `media.channel.api` as an umbrella that inherits the exact HTTP and gRPC consumer-surface references. It introduces no additional transport or runtime surface. The generic registry's separate API candidate mapping does not replace this feature-specific resolution. The legacy desktop, agent, and event exclusions are scoped coordinator definition proposals with explicit rationales; they are not human-owner acceptance or runtime-denial decisions.

These mappings resolve the definition scope only. Keep applicability `PROPOSED`, owner approval and independent acceptance `NOT_CLAIMED`, implementation/runtime `UNKNOWN`, qualification `NOT_EVALUATED`, and execution admission `NOT_ADMITTED`. No owner receipt, human acceptance, publication, runtime support, implementation, qualification, closure, or Delivery readiness is asserted. PXD-186's statement that the extension channels were not mapped is retained as historical review context and superseded for current source scope by this decision. The P0-07 source review is rebound to this decision and the exact current topology, extension, validator, and test bytes; generated status and manifest projections remain the native producer's responsibility.

The feature-scoped mapping changes no PDP-0 constitution source or meaning: all 32 constitutional identities, their twelve normative fields, and their full-array requirement mappings remain unchanged. The P0-05 current-source review is rebound to this same decision and the exact current constitutional inputs, including the updated campaign extension; it records a no-effect source review only. PXD-186 remains preserved as historical review for both affected criteria.

### PXD-189 — Rebind current PDP-0 P0-05/P0-07 source reviews

Under the existing delegated PDP-0 definition-review scope, refresh the exact current-source fingerprints for the P0-05 constitutional mapping review and P0-07 feature/channel applicability review after the source-pin inputs changed. P0-05 rechecks the existing constitutional identities, normative fields, and requirement mappings; P0-07 rechecks the existing 54-surface denominator and the PXD-188 AUD-SPEC-020 proposal-to-topology mapping. The only effect is source-currentness: no product meaning, identity, applicability proposal, disposition, or downstream phase definition changes. PXD-188 remains historical context for the AUD-SPEC-020 mapping.

This review does not promote owner approval or independent acceptance, and claims no implementation, runtime support, qualification, closure, or Delivery readiness. The native PDP-0 producer alone determines source-current development status.

### PXD-190 — Rebind the PDP-0 audit crosswalk source review

Under the existing delegated PDP-0 source-review scope, refresh the audit crosswalk’s exact decision-log fingerprint after PXD-189 was appended. The PXD-189 entry records only no-effect source-currentness rechecks for P0-05/P0-07; it changes no crosswalk row, disposition, semantic evidence, denominator, owner-scope proposal, or phase handoff. Preserve PXD-186 and its prior decision-log pin as historical review evidence, and bind the current crosswalk review to PXD-190.

This source-pin refresh does not claim owner approval, independent acceptance, runtime admission, implementation, qualification, closure, or Delivery readiness. Existing external acceptance states remain unchanged.

### PXD-191 — Rebind coordinated PDP-0 source-currentness reviews

Under the existing delegated PDP-0 review scope, bind the P0-05 and P0-07 current corrective-review records and the 501-row audit-crosswalk current review to this exact source-currentness refresh. The material change since PXD-190 is the appended PXD-190 decision-log entry. Refresh the decision-log and other listed source fingerprints against the final reviewed bytes; preserve PXD-190, PXD-189, PXD-188 and earlier decisions and source pins as history.

This is a no-effect source-currentness recheck. It changes no PDP-0 product meaning, row disposition, applicability proposal, owner-scope proposal, denominator, phase handoff, or acceptance state. Owner approval and independent acceptance remain unclaimed; no runtime admission, implementation, qualification, closure, or Delivery readiness is asserted. The review records do not fingerprint this decision log from within the decision itself, avoiding a digest cycle; the crosswalk and direct review records pin the final decision-log bytes.


### PXD-192 — Rebind PDP-0 historical-baseline test and current source reviews

Under the existing delegated PDP-0 no-effect source-currentness scope, correct the PXD-173 historical candidate assertion to read the immutable baseline candidate from commit `1b3e4a4a10dec00e59f750b360fd3547f70ac70d`, which contains the PXD-173 `af774f4db0a306ac3514475d65170560c345e7a6ecdf17305edb2ac3b9af41fe` observation. Retain exact PXD-183/PXD-185 successor checks. Rebind the P0-05/P0-07 direct reviews and the 501-row crosswalk review to the resulting current source bytes, preserving PXD-191 and earlier reviews and pins as history.

This is a test-baseline and source-currentness correction only. It changes no PDP-0 meaning, status, denominator, row disposition, applicability proposal, owner-scope proposal, phase handoff, or acceptance state. Owner approval and independent acceptance remain unclaimed; runtime admission, implementation, qualification, closure, and Delivery readiness are not asserted. This decision entry does not fingerprint the crosswalk; the crosswalk and direct review records pin the final log bytes.

### PXD-193 — Refresh PDP-0 audit and applicability pins after the PDP-1 proposal handoff

Under the user's delegated Media product-definition coordination scope, review the exact current delta to `.product-experience/source-manifest.yaml` and `scripts/report-media-pdp-readiness.mjs` after the PDP-1 rule-management proposal handoff, and the later PDP-2 proposal-only interface, accessible-control, state-presentation, and handoff definitions. The manifest records the current authored P1/P2 source and provenance fingerprints; reporter additions remain within phase-specific census and verification inputs. These downstream definitions do not change PDP-0 meaning, applicability, scope, or predicates. The P0-03/P0-07 source criteria are unchanged. Refresh the PDP-0 501-row audit crosswalk's manifest fingerprint and the P0-05/P0-07 current-source review pins, preserving PXD-192 and earlier reviews as history.

This is a no-effect source-currentness review. It changes no PDP-0 product meaning, audit disposition, applicability proposal, owner-scope proposal, denominator, phase handoff, or acceptance state. Owner approval and independent acceptance remain `NOT_CLAIMED`; no runtime admission, implementation, qualification, closure, or Delivery readiness is asserted. The current crosswalk and direct-review records pin the exact current source bytes; the native PDP-0 producer alone determines development completion.

### PXD-194 — Rebind PDP-0 source observations after source-manifest regeneration

Under the user's delegated Media product-definition coordination scope, review the generated `.product-experience/source-manifest.yaml` refresh after PDP-1 definition edits. The regenerated manifest has exact-byte SHA-256 `bd92548e1d21717c037e32c327f43adb0b05d6281e1d0524633aacf2585e928e`; its changed records and dependency edges are provenance projections of the current canonical sources. The PDP-0 requirements, capabilities, acceptance definitions, audit target IDs, dispositions and source text are unchanged by this refresh. Rebind the PDP-0 audit crosswalk and current direct-criteria observations to the regenerated manifest while preserving all earlier pins and reviews as history.

This is a no-effect PDP-0 source-currentness review. It changes no PDP-0 meaning, applicability, 501-row disposition, owner-scope proposal, 54-identity denominator, downstream phase handoff, or acceptance state. Current observations remain pending where specified. Owner approval and independent acceptance remain `NOT_CLAIMED`; no runtime admission, implementation, qualification, closure, or Delivery readiness is asserted. The native PDP-0 readiness producer alone determines current-source development completion.

### PXD-195 — Rebind PDP-0 observations after current PDP-1 source updates

Under the user's delegated Media product-definition coordination scope, review the exact current source delta after the Recorder Studio PDP-1 edit-result contract update and owner-candidate observation refresh. The generated `.product-experience/source-manifest.yaml` now fingerprints the current authored sources at SHA-256 `ae0360ac506edc38fa0c52301e6b08e996b81ea6b09bf474aaef832384d1b0cb`; `.product-experience/pdp-1-domain-data/recorder-studio-contracts.yaml` is `cb37e443d3f7fcce968399d8ed3e0bb5b27535f0954ac70da21bd376d9c40cb2`; the 501-feature owner-candidate observation file is `ce0b54be12c655438b099311dd72adc9f996faca8c36bc2dfd6daf34e2d1376c`; and its focused test is `2a939d149a6b5491549ff286da3bb96aff52b8aaaef9384124546a32a40740ed`. Rebind current PDP-0 source observations and surface-row fingerprints to these exact bytes while preserving historical pins and the existing 501-row dispositions.

This is a provenance-only PDP-0 review. It changes no PDP-0 product meaning, applicability, 501-row disposition, owner-scope proposal, 54-identity denominator, phase handoff, or acceptance state. A pending PDP-1 candidate value-drift observation remains owned by PDP-1 and is not resolved or accepted by this review. Owner approval and independent acceptance remain `NOT_CLAIMED`; no runtime admission, implementation, qualification, closure, or Delivery readiness is asserted. The native PDP-0 readiness producer alone determines current-source development completion.

### Internal PDP-1 definition decision — J-13 exact render output result

Under the user's delegated Media product-definition coordination scope, define the PDP-1 terminal render-result meaning needed by the existing J-13 journey and `media.operation.action.submit-render` contract. The exact owner-controlled, immutable resolved render plan and render profile versions declare the expected output slot set; input, target, rig, scene, or artifact counts never determine output cardinality. A result binds the exact request and fingerprint, logical job and revision, source snapshot and versions, plan/profile versions, J-13 rig and scene versions, each expected output slot, its immutable registered artifact version and receipt, and that output's conversion-loss disposition. `COMPLETED` requires the exact expected set and durable authoritative result. `PARTIALLY_SUCCEEDED` requires explicit partial permission and a closed disposition for every expected slot with no consequential unknown. Duplicate, extra, missing, mismatched, or unknown results prevent either success state; `OUTCOME_UNKNOWN` and `RECONCILING` remain distinct while evidence is unresolved.

This is a coordinator-authored internal PDP-1 definition decision under user delegation. It preserves PDP-0's J-13 meaning and does not claim a human owner decision or acceptance, independent review, runtime behavior or production, PDP phase acceptance/closure, delivery, or release qualification. The decision is definition-only; it adds no operation identity and grants no runtime or execution admission.

### PXD-196 — Resolve PDP-0 asset and generated-audio rights meaning and rebind exact current reviews

Under the user's delegated Media PDP-0 definition-review scope, resolve two source-grounded Product Truth gaps found while reviewing the exact current 501-row audit. `MEDIA-REQ-CAP-ARTIFACT-AC-05` and `media.artifact.search` now define Studio search over the governed asset store for an explicit declared intended-use scope: only an exact immutable asset version with current authoritative per-version rights/license evidence expressly permitting that scope is eligible. Missing, unknown, denied, expired, revoked, restricted, incompatible, or unresolved evidence is never eligible; an unresolved candidate remains UNKNOWN/review-required, not an empty eligible result. This defines candidate eligibility only; it does not interpret law or license terms, establish legal clearance, promise ranking/completeness, or add external-catalog search. `MEDIA-REQ-CAP-GENERATE-AUDIO-AC-05` separately binds each generated music/effect checkpoint to its exact immutable identity and version, applicable license and use scope, and declared purpose. It fails closed when the checkpoint evidence is absent, unknown, denied, restricted, expired, or incompatible, including noncommercial checkpoint weights used for a commercial purpose. Similarity analysis is not rights clearance; no copyright finding or legal judgment is claimed.

Reconcile `AUD-ASSET-009` to the exact governed asset-search acceptance case and search/derive/retain capabilities, and `AUD-MUSIC-014` to the exact generated-audio checkpoint-rights case. Keep both rows `BOUND_EXISTING` against the now-authored canonical definitions, preserve their exact imported feature and acceptance text, and retain license interpretation, per-use legal determination, model/provider behavior, implementation, and qualification as separate handoffs. No audit row is added or removed: retain 428 original plus 73 third-pass IDs, 501 unique rows, 499 `BOUND_EXISTING`, two `POST_PDP_IMPLEMENTATION_ONLY`, and zero unresolved PDP-0 rows. Retain the canonical 462 capability leaves, 38 requirement families, 19 intents, and 462 adjudications.

For `P0-07`, bind all 61 exact declarative acceptance cases to their owning surface scopes, closing the 48 previously unresolved case/surface pairs without duplicate identities: Recorder/Production Studio 37 (20 profile cases plus 17 distinct cases), Interactive Demo Player 8 (3 plus 5), and Recorder Orchestrator 25 (13 plus 12). Preserve the full current campaign denominator of 26 physical candidates, 7 compositions including root, 21 logical consumers, and 54 registered identities; this case mapping adds no surface. The generic Web partition remains 77 applicable and 385 not applicable, and CLI remains `NOT_ADMITTED` where the feature proposal supplies no invocation semantics.

The PDP-1 source edits recorded by PXD-193 through PXD-195 did not change PDP-0 product meaning and were not the reason for this semantic correction. Their whole-file source-manifest, decision-log, and mixed-phase candidate pins caused avoidable PDP-0 currentness invalidation. Replace those broad pins with deterministic, validated PDP-0 projections: preserve global product/PDP invariants, PDP-0 artifact identities and PDP-0 dependency edges, and only the external-owner observations explicitly referenced by current P0 sources; fingerprint the exact anchored PXD decision section and exact PDP-0 review/owner-candidate populations; exclude unrelated downstream records and dependent edges. Keep direct pins on canonical PDP-0 sources, topology, surface registry, campaign input, exact audit rows, and reviewed P0 evidence. A downstream-only record or appended PDP-1 decision must not change a PDP-0 projection; a changed PDP-0 requirement, ownership, P0 dependency, referenced external observation, P0 decision section, or reviewed candidate row must invalidate it. Unknown projection fields or changed membership fail closed.


PXD-196 also records the current P0-01 review of the authored search meaning: license-eligible search requires the actor-declared intended-use scope and exact immutable version; unresolved rights evidence stays UNKNOWN or review-required. The full 501-row audit, 462 capability identities, and existing requirement/capability denominators remain intact. The P0-02 current-source recheck reviewed all 462 capability profile/bounds joins; the new search intent and scope parameter leave the exact search bounds reference, page-size range (1–100), continuation-token limit (512), and all profile/bounds dispositions unchanged. These are source-definition checks, not runtime or admission claims.


This is a coordinator-authored PDP-0 source-definition review and source-cut correction under the user's delegation. The source review verifies exact current definitions and provenance only. Owner approval, independent acceptance, legal clearance, qualified model/copyright review, runtime behavior, implementation, qualification, native phase closure, and Delivery readiness remain `NOT_CLAIMED`/`NOT_EVALUATED`; the native PDP-0 producer alone determines source-current `DEV_COMPLETE`.

### PXD-197 — Bind J-10 continuity observations to exact generated candidates

Under the user's delegated Media PDP-0 definition-review scope, make the J-10
completion identity explicit: every continuity observation applies only to the
exact generated candidate artifact/version it reviews. Preserve that
candidate-to-observation join together with the exact reference versions,
controls, candidate ordering, review notes, and selected continuity regions.
If candidate identity/version is absent, stale, ambiguous, or mismatched, the
continuity result remains UNKNOWN and must not be transferred to another
candidate. This narrows the identity of the existing continuity outcome; it
does not claim that continuity proves personal identity, that a candidate was
registered or produced, or that a model/provider is qualified or available.

This is a coordinator-authored PDP-0 source-definition correction under the
user's delegation, prompted by a downstream source trace that could otherwise
have invented the candidate-to-result join in PDP-1. It does not claim human
owner approval, independent acceptance, runtime execution, implementation,
qualification, native phase closure, delivery, or release readiness. Refresh
only the directly affected PDP-0 source-current records and the dependent
J-10 PDP-1/PDP-3 definitions after this clause is frozen.

### PXD-198 — Scope track-solo evidence without broadening the edit claim

Under the user's delegated Media PDP-0 definition-review scope, bind the solo
portion of `AUD-EDIT-007` to the existing `media.animation.editing.track.solo`
capability and `MEDIA-REC-P0-AC-080`, whose exact capability leaf and parent
requirement are source-bound. Preserve the audit row's exact feature and
acceptance text and its current disposition. This evidence covers the declared
solo selection and isolation result only; it does not establish PDP-0 meaning
for track lock or effects bypass, nor does it prove parity across all 52 edit
kinds. Keep those operation details in the existing PDP-1 handoff. Do not add a
capability or claim owner acceptance, independent acceptance, implementation,
qualification, closure, or Delivery readiness.

### PXD-199 — Close PDP-0 clock and fidelity distinctions and map the complete capability population

Under the user's delegated Media PDP-0 definition-review scope, make the
Product Truth clock taxonomy exact: source/video presentation time, audio
sample time, story/explanation time, simulation execution time, and wall-clock
time. PTS identifies source presentation position; DTS remains decode-order
metadata in the declared source time base, not a sixth product clock. Every
conversion names its source and destination domains and time bases/rates,
origin, uncertainty, and explicit interval/rounding policy. Story pause or seek
does not advance simulation time unless an explicit bounded model command says
so. Do not infer alignment, convert implicitly, or silently discard uncertainty.

Keep visual level of detail, visual quality/fidelity, domain-model fidelity,
and validation tier as separate reported axes. Preserve TutorPutor ownership
and exact source meanings for F0–F4; Media does not create an alias tier or
infer scientific validation from render detail, resolution, polygon count,
visual similarity, or presentation quality. PDP-1 may define typed conversion
representations but may not redefine or collapse these PDP-0 distinctions.

Record recommendation-only A–Q mappings for all 462 canonical PDP-0
capability leaves in exact source order, alongside the 428 original audit-row
cluster recommendations. Preserve the separate 73-item third-pass audit
partition and all 501 exact IDs. These coordinator recommendations make the
complete capability denominator reviewable; they are not canonical product
meaning, owner acceptance, independent acceptance, or proof that a capability
is implemented. Keep exact direct, contextual, family-scope, and absent audit
joins distinct; do not invent a leaf capability or feature-specific case to
eliminate a mapping gap. Preserve the 84 Recorder and 61 declarative cases and
the 462 capability leaves without changing their identities or denominator.

This coordinator-authored PDP-0 source-definition correction and traceability
reconciliation is based on the exact current requirements, time/fidelity
record, 501-row crosswalk, blueprint, capability list, and isolated A–Q
recommendation slices. Owner approval, independent acceptance, qualified
scientific or legal review, runtime behavior, implementation, qualification,
native phase closure, and Delivery readiness remain NOT_CLAIMED or
NOT_EVALUATED. The native PDP-0 producer alone determines source-current
DEV_COMPLETE.

### PXD-200 — Repair feature-specific PDP-0 meanings before downstream handoff

Under the user's direct delegation to complete the attached Media PDP-0–3
development-definition plan, correct the current PDP-0 definitions for the 20
source audit rows whose earlier `BOUND_EXISTING` dispositions were not supported
by feature-specific semantic outcomes: `AUD-ASSET-003`, `AUD-ASSET-004`,
`AUD-ASSET-006`, `AUD-ASSET-012`, `AUD-TTS-012`, `AUD-TTS-021`,
`AUD-DSP-003`, `AUD-DSP-014`, `AUD-DSP-016`, `AUD-DSP-018`,
`AUD-MUSIC-003`, `AUD-VISION-006`, `AUD-VISION-013`, `AUD-VISION-017`,
`AUD-MOTION-007`, `AUD-MOTION-008`, `AUD-DIRECT-005`, `AUD-DIRECT-017`,
`AUD-SOCIAL-006`, and `AUD-SOCIAL-009`. Preserve every original audit ID and
source phrase, all 501 source rows, all 462 capability identities, all 38
requirement families, and the existing 84 Recorder plus 61 declarative
acceptance cases. Add 21 narrowly scoped acceptance cases to express the
missing meanings and their rejection/unknown conditions.

Define project/library hierarchy and smart-bin membership, source-version and
time-bounded artifact search, caption import/export, ordered per-segment
authorized-speaker assignments, per-voice reusable effect chains and derived
audio provenance, local gain/pan automation and speech-region editing,
explicit channel-layout handling, captured-versus-generated ADR/room-tone
placement, uncertain safe-area placement candidates, editable branded motion
templates, supported beat-grid/downbeat/tempo observations, source-time
highlight and audience/channel variant candidates under declared ranking
objectives, and source-grounded title/description/chapter candidates. Preserve
rights, exact-source lineage, uncertainty, no-default-ranking, no-silent-
fallback, reviewable-candidate, and no-implicit-commit/render distinctions.

For `AUD-MOTION-008`, the current definition covers material-property
animation; arbitrary user-authored shader source/execution is explicitly
unsupported in this product baseline. Do not imply a shader sandbox or claim
execution support. A future change in this scope requires a new versioned
decision and capability identity review.

Correct the crosswalk only after these source definitions exist, linking each
row to its exact current capability and acceptance case; represent
`AUD-MOTION-008` as an explicitly scoped unsupported outcome. Preserve the 501
identity denominator and separate all downstream operation, interface,
experience, implementation and qualification handoffs. This records a
coordinator-authored source correction under the user's delegation; human
owner approval, independent semantic acceptance, specialist/legal/scientific
review, runtime execution, implementation, qualification, native phase
closure, Delivery and release remain unclaimed. The native PDP-0 producer
alone determines current-source `DEV_COMPLETE`.

### PXD-201 — Correct feature-specific audit crosswalk evidence

Under the user's direct delegation to reconcile the PDP-0 audit coverage, correct the exact feature-to-definition evidence for `AUD-SPEC-001`, `AUD-SPEC-003`, `AUD-SPEC-009`, `AUD-SPEC-015`, `AUD-DSP-002`, `AUD-MUSIC-014`, `AUD-GEN-013`, `AUD-GEN-025`, `AUD-GEN-027`, `AUD-OPS-013`, `AUD-CAP-017`, `AUD-CAP-022`, `AUD-CAP-025`, `AUD-ASSET-013`, `AUD-ASSET-017`, `AUD-ASR-017`, `AUD-TTS-022`, `AUD-CLONE-010`, `AUD-CLONE-011`, and `AUD-CLONE-016` in the 501-row PDP-0 crosswalk. Preserve every source audit ID and phrase, the 501-row denominator, the 499 `BOUND_EXISTING` and 2 `POST_PDP_IMPLEMENTATION_ONLY` dispositions, and the 462-leaf historical owner-adjudication denominator.

Bind recipe specification compilation to the proposed recipe compiler and Recipe Template AC07–09; scene patch/merge to the proposed project patch/merge definition and Project AC07; multitrack controls to Compose AC11; action-linked crop/focus to smart crop and Stream AC05; aspect-safe framing to smart crop and Compose AC10; action-effect readback to Stream AC07, Quality AC13, and `media.quality.inspect`; SMPTE source-time mapping to source-reference resolution, Artifact AC11, and the clock/time-fidelity definition; project backup/restore to version/restore and Project AC08; paired streaming recording/transcription to transcription AC07 and the recording/output registration meanings; remote worker provenance to Provenance AC05; and the video camera, preset, shot-condition, scheduler, and clone/watermark rows to their exact feature meanings and cases as recorded in the crosswalk.

For `AUD-MUSIC-014`, preserve the mismatch between its copyright-similarity feature label and checkpoint-rights source acceptance text. Map the label only to the proposed bounded similarity observation and Quality AC14; map the acceptance text to generated-audio checkpoint rights and use-scope cases. Similarity does not establish ownership, infringement, legal clearance, or permission to use. Do not assert an age threshold, protected-public-figure legal test, or authorship/watermark qualification.

The six referenced campaign extension definitions remain coordinator-authored proposals pending exact owner applicability and admission. This decision does not add owner-adjudicated leaves, assign surface/channel N/A, claim owner acceptance, independent review, legal or specialist signoff, implementation, qualification, closure, or Delivery readiness. PDP-1 operation-contract and BUILD verification work remain separate downstream handoffs. Preserve PXD-199 and PXD-200 as history; this is the current crosswalk review only.

### PXD-202 — Record complete PDP-0 definition-extension applicability proposal

Under the user's direct delegation to complete and review the PDP-0 source
definitions, enumerate each of the six separately proposed capability
extensions across all 11 channel identities and all 54 registered PDP-0
surface identities. Keep these six definitions outside the historical 462
owner-adjudicated capability-intent records. Preserve the exact source audit
owner-surface candidates: CLI on Recorder Orchestrator for specification
compilation, scene patch/merge, and job scheduling; Web on Production Studio
for bounded audio-similarity assessment, video preset management, and shot
condition management.

Represent the full 3,564 channel-by-surface cells with exact source refs and
separate 324 extension-by-surface summaries. The coordinator proposal contains
12 direct candidate channel/surface cells and 15 derived aggregate proposal
cells. Composite proposals remain derived from descendant applicability and
their own obligations; they are not direct owner decisions. Existing support-
only surfaces contribute 528 source-backed N/A channel/surface cells and the
archived consumer contributes 66. Keep all 2,943 remaining channel/surface
pairs `UNKNOWN_PENDING_OWNER_DECISION`; a declared support list, an absent
channel mapping, or a topology relation does not establish N/A. Record one
phase-local P0-07 task across the 45 active surfaces and keep the Discovery
barrier `FAIL` until the applicable owner-scope decisions are source-current.

This is a coordinator-authored, source-bound applicability proposal and
current-source review only. It does not add owner-adjudicated leaves, finalize
any unknown, grant the coordinator semantic-owner authority, claim owner
approval or independent acceptance, admit runtime execution, perform native
closure, or enter Delivery. Preserve the 462 historical owner records and the
separate PDP-1, Build, closure, and Delivery handoffs.

### PXD-203 — Correct recursive composite applicability derivation

Supersede only the aggregate counts and composition-resolution result in
PXD-202. Resolve each proposed capability's registered owner surface to exact
PDP-0-applicable physical descendants, then follow explicit topology
`CONTAINS` membership recursively through nested compositions. A direct
support-only or archived physical child cannot make a composition applicable;
topology adjacency or absence from a map alone never establishes a positive
or N/A decision. Composite rows remain derived aggregate proposals and include
their own obligations in the aggregate review; they are not direct leaf owner
decisions.

The corrected proposal still covers six extensions, 462 historical owner
adjudications, 11 channels, and 54 surface identities (3,564 channel/surface
cells). It contains 12 direct candidate cells, 18 recursively derived
aggregate proposal cells, 2,940 `UNKNOWN_PENDING_OWNER_DECISION` cells, 528
source-backed support-only N/A cells, and 66 archived N/A cells. At the
extension-by-surface level, the corresponding counts are 12 direct, 18
derived, 240 unknown, 48 support-only N/A, and 6 archived N/A.

PXD-202 remains historical and its former 15-derived/2,943-unknown totals are
superseded by this topology-corrected projection. The proposal remains
incomplete pending exact owner decisions for every unknown channel/surface
cell; owner approval and independent acceptance remain `NOT_CLAIMED`, runtime
execution remains `NOT_ADMITTED`, and the Discovery barrier remains `FAIL`.
This is a PDP-0 coordinator source review only; it does not complete native
phase validation, owner acceptance, closure, Build, or Delivery.

### PXD-204 — Reconcile six current-source feature-audit bindings

Under the user's direct delegation to coordinate Media PDP-0 definition work,
recheck the exact current requirements, capability leaves, and original audit
rows for `AUD-TTS-017`, `AUD-TTS-018`, `AUD-DSP-007`, `AUD-DSP-019`,
`AUD-MUSIC-008`, and `AUD-MOTION-012`. Preserve the 501 audit IDs and source
phrases; do not treat mismatched imported acceptance-family text as semantic
coverage. The review finds no remaining PDP-0 meaning gap in these six rows:
TTS-017 is defined by Speech Synthesis AC-03; TTS-018 by AC-05; DSP-007 by
Master Audio AC-03; DSP-019 by Master Audio AC-03/04; MUSIC-008 by Rights
AC-03 plus Generate Audio AC-04; and MOTION-012 by Recipe Template AC-10.

Correct the current crosswalk to these exact source cases and remove misleading
leaf-level evidence for room matching/equalization. For TTS-017, explicitly
distinguish response-text composition from speaker-conditioned audio. For
MOTION-012, bind data-bearing chart values to the exact source fields, schema,
transformation, and source version. Focused regression assertions cover the
positive/negative semantics and retain source-acceptance mismatch as provenance.

This coordinator-authored source review does not create new capability IDs,
change the 462 historical owner-adjudication denominator, grant owner or
independent acceptance, resolve the separate campaign-extension applicability
proposal, admit execution, complete native PDP-0 validation, enter Build, or
authorize Delivery. The six extension proposal remains at 12 direct, 18 derived,
2,940 unknown, 528 support-only N/A, and 66 archived N/A cells under PXD-203;
its exact owner decisions remain outstanding and the Discovery barrier remains
`FAIL`.

### PXD-205 — Correct the AUD-DSP-007 capability join blocker

The PXD-204 crosswalk review overstated the exact source coverage for
`AUD-DSP-007`. Current `MEDIA-REQ-CAP-MASTER-AUDIO-AC-03` defines the parent
transformation boundary and rejects substituting room matching for creative
delay, chorus, flanger, or reverb, but neither the `media.master.audio` family
nor its parent requirement lists a corresponding capability leaf. The audit
row's `canonical_media_pdp_id` is null, its source mapping remains unverified,
and its proposed `media.surface.production-studio` scope is not owner accepted.
No exact existing leaf can be cited without semantic substitution.

Correct only this row's current disposition to
`BLOCKED_EXTERNAL_OWNER_DECISION`. The Media product semantic owner must decide
whether these creative effects are in product scope and, if included, provide
or authorize the stable capability identity and exact family/requirement
binding; if excluded, the owner must record the explicit scope rationale. Keep
AC-03 as parent-level evidence only, preserve the audit acceptance phrase as
provenance where it describes later measurement/qualification, and do not map
the row to `media.master.audio.room-match` or create a new capability ID under
this coordinator correction. The other five PXD-204 bindings remain current.

This correction records a coordinator finding, not the missing owner decision.
Owner approval, independent acceptance, implementation, qualification,
closure, and Delivery readiness remain unclaimed. PDP-0 remains in Discovery;
the P0-07 extension applicability decision is a separate blocker.

### PXD-206 — Reconcile current PDP-0 projections after feature-meaning corrections

Under the user's delegated PDP-0 definition-review scope, refresh only the
current-source projections affected by PXD-200. The canonical capability file
contains 468 definitions: 462 historical owner-adjudicated leaves plus six
separately recorded campaign proposals. Keep those populations distinct.

The exact typed input population remains 462 leaves and 939 slots. Its distinct
shared shape count is 144, not the historical 142: PXD-200 added the ordered
segment-speaker alternative to `media.speech.synthesis.speaker.condition` and
made channel layout explicit for `media.master.audio.stereo-width`. Preserve
142 in the historical PXD-171 review; update the current profile projection to
144. Rejoin the three Compose local-candidate output shapes, the ordered-speaker
input alternatives, and the stereo-width input shape in the P0 quality
applicability projection. The 1,848-row measure applicability projection is
rejoined and retains its source dispositions, admission, baseline, target, and
qualification states.
Refresh the three affected Compose trust-reconstruction branches to state that
their local versioned candidate is not rendered media and does not imply a
project commit or completed render. Keep all measurement, measurement target,
qualification, and runtime states unchanged and unevaluated.

The existing `ownerCapabilityLeafAdjudication` rows remain unchanged. Their
stored artifact-type fields still say `versioned-composition-and-render-manifest`
for the three Compose leaves, `authorized-speaker-reference` for the ordered
speaker input, and `delivery-and-loudness-context` for the stereo-width input.
These five exact type differences require the Media semantic owner to adjudicate
the changed meanings before the affected leaves can be represented as
owner-current. This review records the coordinator's
source-bound proposal only. It does not claim owner approval, independent
acceptance, legal or specialist signoff, implementation, qualification,
native PDP closure, or Delivery readiness. Preserve PXD-171 and PXD-196 as
history; the native PDP-0 producer alone determines current-source
`DEV_COMPLETE`.

### PXD-207 — Resolve current PDP-0 owner meaning and exact extension scope

Under the user's explicit delegation to review, decide, and authorize
source-backed Media product-owner decisions, resolve the PDP-0 definition
decisions surfaced by PXD-205, PXD-206, and PXD-203. Record this as a delegated
product-definition decision; it does not impersonate an identified human
owner, constitute independent acceptance, or authorize implementation or
runtime execution.

For the five exact PXD-206 owner-leaf type differences, adopt the current
PDP-0 meanings: the three Compose leaves return
`local-versioned-composition-candidate`; speaker conditioning accepts
`authorized-speaker-reference-or-ordered-segment-speaker-map`; and stereo
width accepts `delivery-target-channel-layout-and-loudness-context`. Preserve
PXD-171, PXD-196, and PXD-206 source cuts as historical records. Update the
current capability-leaf rows and their current-source projections together.

Include `AUD-DSP-007` in product scope. Add the exact leaf
`media.master.audio.creative-effect.apply` to the `media.master.audio` family
and bind it to `MEDIA-REQ-CAP-MASTER-AUDIO` and its AC-03 case. Its defined
meaning covers the explicitly selected delay, chorus, flanger, or reverb
effect and versioned effect parameters, including ordered effect-chain
provenance. It prepares only a local source-preserving derived-audio
candidate. It does not substitute room matching, imply rendered or committed
audio, or claim a quality pass. Keep this new definition separate from the
historical 462 owner-adjudicated leaves and preserve the 501 original audit
identities.

Resolve extension applicability for the six existing PDP-0 definition
extensions and the new creative-effect leaf using the exact source-owner
surface and candidate channel stated in each decision record. The applicable
leaf scope is that exact logical owner surface and its linked physical package;
the repository root and the three compositions that recursively contain that
scope are derived aggregates. Explicitly record all other active channel and
surface pairs as not applicable to that exact product scope, with stable
feature/channel/surface identities and source-backed rationale. Retain
topology-backed support-only and archived N/A dispositions. In particular,
`media.channel.api` remains protocol-neutral and does not imply HTTP, gRPC, or
SDK applicability. No implementation state, absent mapping, or missing
feature record is used as an N/A rationale.

The exact feature, channel, surface, source, and disposition rows are recorded
in `.product-experience/pdp-0-product-truth/applications-channels.yaml#coordinatorDefinitionExtensionApplicability/records`
and the source-generated PDP-0 surface matrix. PXD-207 supersedes only the
identified open semantic and applicability decisions; it does not rewrite
historical evidence. User-delegated product-definition decisions are
recorded, independent acceptance remains `NOT_CLAIMED`, execution admission
remains `NOT_ADMITTED`, and legal, scientific, security, specialist, native
closure, implementation qualification, and Delivery claims remain outside
this decision. PDP-0 becomes `DEV_COMPLETE` only when its current-source
producer validates zero outstanding definition tasks.

### PXD-208 — Require authorization for governed asset and checkpoint use

Under the user's explicit delegation to make bounded PDP-0 product-definition
decisions, clarify `MEDIA-REQ-CAP-ARTIFACT-AC-05` and
`MEDIA-REQ-CAP-GENERATE-AUDIO-AC-05` so their actors are authorized. The exact
artifact-search capability meaning requires an authorized search scope and
reports unresolved authorization as denied or unknown; its prior actor phrase
named a Studio creator without stating that prerequisite. Audio generation's
parent requirement likewise requires an explicit authorized binding, while
its checkpoint-specific case binds the request to license and use-scope terms.
The case now states that its creator is authorized to make that request. An
actor role does not itself grant permission.

These changes add only the explicit authorization precondition to the two
PDP-0 cases. They do not change exact asset-version, current rights/license
evidence, intended-use, checkpoint identity, UNKNOWN, or non-legal-clearance
requirements. This is a user-delegated PDP-0 source decision only; it does not
claim a human owner signature, independent acceptance, implementation,
qualification, runtime admission, native closure, or Delivery readiness. Any
source-bound current projections affected by this requirement edit must be
refreshed at their owning PDP-0 records.

### PXD-209 — Bind caption import to an exact source-version observation

Under the user's explicit delegation to complete PDP-0 definition work, resolve
the exact sidecar/embedded-caption import meaning already required by
`MEDIA-REQ-CAP-ARTIFACT-AC-08` and the original feature `AUD-ASSET-012`.
`media.artifact.import` may include an optional caption-track observation only
when an authorized sidecar or embedded track is explicitly requested and
observed for the exact immutable imported source version. Preserve the observed
track identity/location, declared source timebase and any explicit mapping,
language/format when known, and whether it was observed embedded or supplied as
an authorized sidecar. Missing, malformed, or unknown mapping remains explicit;
this observation does not alter source media, establish caption correctness,
or register/replace a canonical artifact. Caption delivery remains a separate
`media.deliver.subtitles` outcome with its own destination and authorization.

Update the PDP-0 audit crosswalk for `AUD-ASSET-012` to bind both exact
capabilities and the import/export requirements while retaining its original
source phrase and mismatched source-acceptance text as provenance. Operation
wire/domain semantics remain PDP-1; interface grammar and journey behavior
remain PDP-2/PDP-3. Preserve the 501 audit identities and the historical 462
owner-adjudication cohort; no new capability identity or cohort membership is
created.

This is a user-delegated PDP-0 source-definition decision, not a named human
owner signature or independent acceptance. It asserts no parser implementation,
format support, runtime admission, caption accuracy, qualification, legal
determination, native closure, or Delivery readiness. PXD-171 remains an
immutable historical source cut; its current-source successor must bind this
exact optional output and requirement case without changing PXD-171's record.

### PXD-210 — Reconcile current PDP-0 source observations without changing meaning

Record the current raw source fingerprints and exact selected target projections
for the additive PDP-0 observations previously bound to PXD-139, PXD-130,
PXD-196, and PXD-206, plus the PDP-0 rows in the 199-claim candidate artifact.
Where the exact selected target projection is unchanged, this is a source-pin
refresh only. Preserve every predecessor decision, source digest, target digest,
and historical observation. Do not infer semantic equivalence, owner approval,
independent acceptance, implementation, qualification, closure, or Delivery
readiness from this reconciliation.

One previously selected PDP-0 locator changed and remains unresolved:
`MPSEM-0172-C002` at
`capabilities.yaml#/capabilities/@id=media.multimodal.describe/outcome`.
Preserve its old projection digest, record the exact current projection digest,
and do not represent the selector as unchanged or semantically approved. The
current semantic route requires a separate PDP-0 correction to the exact
capability-naming rule in `requirements.yaml`; this record does not perform
that correction. The prior `MPSEM-0278-C001` and `MPSEM-0311-C004` locator
projections are historical; their exact current review bindings remain the
current selectors for PXD-210's equality checks. The full source cut and
per-claim predecessor/current projection fingerprints are recorded in
`docs/implementation/verification/pdp-38/pdp0-current-source-reconciliation-pxd210.json`.

### PXD-211 — Correct current P0 migration routes and PDP-0 audit mappings

Correct the current PDP-0 owner route for `MPSEM-0172-C002` to the exact `requirements.yaml#ownerDefinedCapabilityNamingRules/@id=media.requirement.capability-identities-name-media-semantics.v1` definition. The route covers semantic identity, provider separation, and explicit aliasing; preserve the former `media.multimodal.describe/outcome` locator and its source/value pins as history. Correct `MPSEM-0278-C001` to `qualification-policy.yaml#/decisionRules/6`, the exact six-dimension separate-observation rule, preserving `/decisionRules/5` as history. Correct `MPSEM-0311-C004` to the PDP-0 `media.job.submit/ownerDefinition/idempotencyExpiryContract`: retain UNKNOWN_OUTCOME through missing or expired idempotency evidence, forbid a fresh identity from bypassing unresolved work, keep artifact retention independent, and hand off exact per-operation duration/storage/lookup/expiry to PDP-1. Preserve artifact `EXPIRED` as separate cleanup meaning.

Correct the current PDP-0 mapping for these 29 audit rows while retaining all 501 source identities: `AUD-ASSET-003`, `AUD-ASSET-004`, `AUD-ASSET-006`, `AUD-ASSET-012`; `AUD-TTS-012`, `AUD-TTS-021`; `AUD-DSP-003`, `AUD-DSP-014`, `AUD-DSP-016`, `AUD-DSP-018`; `AUD-MUSIC-003`; `AUD-VISION-006`, `AUD-VISION-013`, `AUD-VISION-017`, `AUD-VISION-016`; `AUD-MOTION-007`, `AUD-MOTION-008`; `AUD-DIRECT-005`, `AUD-DIRECT-017`; `AUD-SOCIAL-006`, `AUD-SOCIAL-009`; `AUD-EDIT-013`; `AUD-GEN-014`, `AUD-GEN-015`, `AUD-GEN-026`, `AUD-GEN-028`; `AUD-CAP-026`; `AUD-INTER-008`; and `AUD-CROSS3-003`. Each row preserves its imported source title and acceptance text verbatim and binds only exact PDP-0 intents/cases. Any unmatched acceptance clause remains provenance-only with an explicit bounded owner-phase handoff; mapping is not acceptance, implementation, qualification, or runtime evidence.

GEN-014/015 are feature-scoped compound candidate observations in `campaign-extensions.yaml#records`, outside the historical 462 capability / seven additive-definition population. They name separate requested candidate outputs and relation/timebase state, default the unobserved relation to UNKNOWN, provide no synchronization threshold, and do not assert provider/runtime support or license admission. Existing `drive.audio` and `drive.speech` source-input capability meanings remain intact. EDIT-013 keeps freeze hold and reverse source-time mapping distinct and as local candidate effects. GEN-026 binds candidate recast to the applicable rights decision; GEN-028 binds motion-brush/region trajectories to generated-video shot conditioning, not scene animation. CROSS3-003 retains agent-tools as a proposed applicable channel with admission pending and execution NOT_ADMITTED; exact CAS/revision/conflict semantics remain a PDP-1 handoff. No owner acceptance or execution admission is claimed.

These are coordinator-authored PDP-0 source-routing and audit-disposition corrections. They do not claim human owner signature, independent acceptance, runtime admission, implementation, qualification, closure, or Delivery readiness. Historical source text, routes, and pins remain retained in predecessor fields. Final current-source pins/status projections are deferred pending review of this consolidated edit set.

### PXD-212 — Reconcile current PDP-0 candidate meanings and 501-row source coverage

Review the consolidated PDP-0 source after PXD-211. The current edit leaves
`media.edit.inpaint`, `media.edit.matte`, and
`media.edit.retime-slow-motion-speed-ramp` define distinct local candidate or
draft outputs. Inpaint and matte remain source-derived, estimated/reconstructed
representations; retime, freeze hold, and reverse remain distinct source-time
mapping candidates. They do not claim canonical registration, project mutation,
runtime availability, or quality qualification. Align each current trust branch,
goal/output join, and quality applicability row with that exact candidate type;
all metric measurement and qualification dispositions remain
`NOT_EVALUATED`. Align `media.artifact.import`'s effect semantic outcome with
its existing owner outcome, including the exact immutable source-version and
explicitly requested/observed caption-track conditions. This alignment adds no
new import behavior or artifact type.

The current source disposition crosswalk preserves all 501 stable audit IDs
(428 original plus 73 focused additions): 499 `BOUND_EXISTING`, 2
`POST_PDP_IMPLEMENTATION_ONLY`, and 0 unresolved P0 rows. This is an exact
source-identity and selector join, not proof of owner acceptance, implementation,
runtime availability, qualification, or delivery. The current P0 meaning for
`AUD-SIM3-009` is linked to the soft-body, cloth, rope, particle, and fluid
capability leaves and their scoped simulation acceptance cases; `AUD-SIM3-010`
is linked to the agent simulation leaf, PRNG/seed/distribution/confidence
constraints, and scoped acceptance cases. Numerical validity and solver-family
qualification remain later gates. PDP-1 operation/payload contracts, PDP-2
interface detail, PDP-3 journey detail, Build implementation, and qualification
stay in their owning phases.

The October 18 plan/reconciliation artifacts remain immutable historical source
cuts. Their statements that all 428 exact reviews remain outstanding and that
the two specialized simulation families lack scoped case candidates are
superseded for current planning by the live PDP-0 crosswalk and this review.
Preserve the original 86 task/experiment identifiers in the source task
crosswalk; do not move Build or qualification work into PDP-0. Refresh the
consolidated current-source review and phase projections against exact current
sources. This coordinator-authored source review makes no human owner approval,
independent acceptance, implementation, measurement, qualification, closure,
or Delivery claim. PXD-208 through PXD-211 remain immutable predecessor cuts.

### PXD-213 — Restore exact speech and dubbing audit joins

Correct only the PDP-0 audit crosswalk bindings for `AUD-TTS-012`,
`AUD-TTS-014`, and `AUD-DUB-003`; retain each imported source title and
acceptance text verbatim. The current PDP-0 definitions already provide
ordered authorized-speaker assignments, explicit unknown/denied admission,
and requested-versus-observed voice identity. This is a crosswalk coverage
repair, not a change to those product meanings.

Bind `AUD-TTS-012` to the text-to-speech and speaker-conditioning leaves and
synthesis AC-02/07/08/09. The per-segment speaker binding, fail-closed
admission, shared profile/context, and requested-versus-observed identity
meanings are covered. The source acceptance's perceptual-distinction claim is
not guaranteed by PDP-0; cloning-specific behavior is not inferred from the
generic admission rule. Keep feature controls/journey detail in PDP-2/PDP-3
and perceptual engine behavior/qualification in their later gates.

Bind `AUD-TTS-014` to the speaker-conditioning leaf and synthesis AC-02 for
authorized profile and fail-closed admission meaning. Locale/style-specific
narrator casting and license selection remain bounded PDP-1 domain details;
the repeated source acceptance text remains provenance and does not expand
this feature's scope.

Bind `AUD-DUB-003` to the dubbing and speaker-conditioning leaves, synthesis
AC-02/08/09, and speech-transcription AC-06. These references cover candidate
dubbing intent, supplied per-segment speaker/locale/source-timing/translation
provenance, authorization, and requested-versus-observed identity. AC-06
explicitly does not establish exported audio/video synchronization. PDP-1
must define measurable synchronization criteria and the intended
identity-control semantics in the operation/domain contract; PDP-2/PDP-3 must
define how those controls and review outcomes are presented in the interface
and journey. Only those source-defined criteria can become later
Build/qualification oracles; the current PDP-0 references are not a
verification oracle. No audible distinction, successful synchronization,
implementation, owner acceptance, independent acceptance, qualification,
closure, or Delivery readiness is claimed.

The 501 stable source IDs and existing disposition counts remain unchanged.
PXD-213 preserves PXD-212 as the predecessor source cut and records exact
current source pins after all affected PDP-0 tests and projections pass.

### PXD-214 — Reconcile current PDP-0 source coverage and applicability

Record the current PDP-0 source cut after the 501-row crosswalk repairs and
source-completeness review of `AUD-OPS-021` and `AUD-CLONE-006`. Preserve the
full 501 source identities, 54-surface denominator, existing 499
`BOUND_EXISTING` and 2 `POST_PDP_IMPLEMENTATION_ONLY` dispositions, and the
historical 462/469/7 population. Correct only invalid selectors and current
source bindings; keep imported audit text verbatim and keep predecessor reviews
PXD-211 and PXD-213 as immutable history.

Define `AUD-OPS-021` as a coordinator-authored PDP-0 proposal for exact,
purpose-bound model-package lifecycle intent. Machine/checkpoint qualification,
missing-model behavior, and no-synthetic-success/no-unauthorized-fallback
semantics bind to current profile, policy, and rights authorities. The current
`reuse-decisions.yaml#notAdmittedByThisRecord` remains in force: package
acquisition, installation, execution, provider selection, and production
activation are `NOT_ADMITTED`. The imported adoption mode and product priority
remain pending owner disposition; no provider, model, or package is selected.
The source topology binds its proposed recorder-orchestrator CLI scope to the
client package and relevant compositions. This scope record is not runtime
support or owner approval.

Define `AUD-CLONE-006` as a coordinator-authored PDP-0 proposal for source-free
synthetic voice design without human reference. Any separately defined future
inference must check applicable voice grants and exact model/checkpoint/source
rights before inference, block when required rights are missing, denied,
unavailable, unknown, expired, or revoked, and attach truthful rights and
provenance to every output. Piper and synthetic/test placeholders never prove
a clone, identity, successful inference, or rights clearance. The source's
`ADOPT_QUALIFIED_MODEL_OR_OWN_RIGHTS` proposal and product priority remain
pending owner disposition. No model/provider is selected and no inference is
admitted. The proposed production-studio web scope is bound to its physical UI
leaf and parent compositions from the current topology.

PXD-214 records current source fingerprints and selector projections for
`MPSEM-0172-C002` and `MPSEM-0030-C001` without asserting semantic equivalence,
owner approval, acceptance effect, implementation, runtime admission,
qualification, closure, or Delivery readiness. Exact source-currentness and
the full per-surface PDP-0 matrix are retained in
`docs/implementation/verification/pdp-38/pdp0-current-source-reconciliation-pxd214.json`
and `docs/implementation/verification/pdp-38/pdp0-surface-phase-status-matrix.json`.
This coordinator source reconciliation has no owner-acceptance or independent
acceptance effect; all 501 imported source clauses remain traceable and no
post-PDP-0 work is promoted into PDP-0.

### PXD-215 — Bind proposal definitions separately in the PDP-0 audit projection

Refresh the PDP-0 source projection after PXD-214 to keep canonical capability
joins distinct from coordinator-authored feature proposals. `AUD-SPEC-020` and
`AUD-OPS-021` each resolve to exact proposal capability, requirement, and
acceptance-case selectors in `campaign-extensions.yaml`; the projection labels
them `COORDINATOR_AUTHORED_PDP0_PROPOSAL_PENDING_OWNER_REVIEW` and does not
present them as canonical capability or requirement records. Their owner
approval and independent acceptance remain `NOT_CLAIMED`.

The current traceability projection contains 501 source IDs: 497 canonical
capability/requirement/case joins, 2 separately labeled proposal-definition
joins, 2 post-PDP implementation handoffs, and zero missing PDP-0 definition
joins. The 462 canonical capability-leaf and 7 current definition-extension
population counts remain unchanged; the two feature-specific proposal records
are tracked in their own source-bound proposal rows.

For PDP-0 validation, preserve exact locators for claims routed to the shared
acceptance authority, but do not require their mutable acceptance content to
match a PDP-0 source cut. That authority's review or receipt is outside this
phase. The PDP-0 migration test validates only the route and non-acceptance
effect for those claims; it does not refresh their acceptance record or claim
receipt.

PXD-215 retains PXD-214, PXD-213, and earlier reviews as immutable predecessor
source cuts. This source reconciliation does not assert semantic equivalence,
owner approval, independent acceptance, implementation, runtime admission,
qualification, closure, or Delivery readiness. The source-bound projection and
current material fingerprints are recorded in
`docs/implementation/verification/pdp-38/pdp0-current-source-reconciliation-pxd215.json`.

### PXD-216 — Reconcile the current 20-leaf PDP-0 capability source cut

Review the 20 capability leaves whose source meaning fields are materially
changed in this PDP-0 source cut. The exact leaf identities, changed meaning
fields, and source fingerprints are recorded in
`docs/implementation/verification/pdp-38/p0-capability-meaning-20-leaf-current-source-review-pxd216.json`.
The review checks each leaf against its unique capability family and
requirement, acceptance-case references, actor and role, intent and outcome,
typed semantic inputs and outputs, profile and bounds, trust branches,
channel applicability, and quality disposition. It preserves leaf-specific
uncertainty, rights, candidate, version, fallback, and unsupported-case
semantics. For `media.artifact.search`, the top-level `supportedParameters`
summary now enumerates every field in its eight-field parameter schema. The
summary for `media.artifact.list` now names only its schema fields `pageSize`
and `pageToken`; it does not describe semantic, transcript, or duplicate
search. Its schema rejects additional fields. The source review found no
additional product requirement.

PDP-0 records no concrete implementation lane as selected or admitted for the
462 canonical leaf records or the seven separately dispositioned definition
extensions. Implementation-lane choice belongs to BUILD planning against the
frozen definitions and reviewed dependency decisions. PXD-207 extension
applicability remains a coordinator-authored applicability disposition, not
owner approval or independent acceptance.

The review is source-definition work only. Owner approval and independent
acceptance are `NOT_CLAIMED`; acceptance effect is none; implementation is not
claimed; runtime admission is `NOT_ADMITTED`; qualification is
`NOT_EVALUATED`; closure and Delivery are not claimed. The exact test and
current-source fingerprints are recorded in the review and PDP-0 status
projections. This decision does not authorize BUILD, closure, or Delivery.

### PXD-217 — Keep legacy multimodal RPCs separate from canonical capability operations

PDP-0 already defines multimodal cross-modal analysis, description, summary,
structured extraction, speaker-to-face association, scene/audio relation, and
source-grounded observation as separate capability intents. PDP-1 keeps those
individual capability-operation records as the canonical domain operations and
uses `media.operation.job.submit.v1` to target one exact operation with its
typed request, purpose, source version, and request identity.

The five observed `MultimodalService` analysis RPCs are source candidates, not
canonical wire bindings. `GenerateDescription`, `AnalyzeCrossModal`, and
`GetInsights` have direct intent candidates for their matching capability
operations, but their legacy request and response messages omit the complete
canonical source-version, typed-request, result-provenance, and uncertainty
join. `ProcessMultimodal` and `AnalyzeVideoWithAudio` bundle distinct result
families without a closed per-result operation selector, so they do not receive
a single canonical operation target. Use separate canonical submissions for
explicitly selected capability operations; do not infer a combined operation.

PDP-1 also disposes every top-level and nested response field in these legacy
messages. The generic `combined_analysis` string does not establish a
source-grounded relation; untyped sentiment, activity, event, score, confidence,
and unbound timestamp or bounding-coordinate values are not carried into the
canonical result. Candidate field mappings remain intent-only and do not imply
wire equivalence.

This disposition does not change PDP-0, accept the legacy protobuf contracts,
or establish a gRPC transport, runtime, provider, or service admission. PDP-2
owns the replacement wire contract for applicable gRPC consumers. Authoring is
within the user-delegated Media product-definition task; owner acceptance and
independent acceptance remain `NOT_CLAIMED`.

### PXD-218 — Refresh PDP-0 quality currentness after PXD-216

PXD-216 is the current semantic review for its 20 capability leaves. Refresh
the PDP-0 quality source-currentness record against the exact PXD-216 review,
its source reconciliation, and the live capability, quality, trust, goal,
requirement, manifest, audit crosswalk, and traceability inputs. Preserve
PXD-213 as an unchanged predecessor record. This refresh does not change
capability meaning, quality disposition, or acceptance state; it records
current source pins and revalidates the existing three quality type joins.

This source-currentness record claims no owner approval, independent
acceptance, implementation, runtime admission, qualification, closure, or
Delivery readiness. Its explicit source fingerprints are retained in
`docs/implementation/verification/pdp-38/p0-quality-current-source-review-pxd218.json`.

### PXD-219 — Accept the original PDP-0 A–Q audit taxonomy crosswalk only

**Authority:** The user explicitly delegated Media app-owner and approval
decisions in this task. This is a bounded decision recorded by Codex in that
delegated capacity; it is not an independent review or another repository's
owner decision.

**Decision:** Accept the 17 A–Q cluster assignments for the 428 original audit
rows as a traceability/index classification only. The two source-pinned review
slices contain 427 rows classified `BOUND_EXISTING`; retain `AUD-OPS-020` as a
PDP-0-excluded Build handoff. Keep all 428 rows visible. The 73 third-pass rows
remain outside the A–Q taxonomy. The accepted taxonomy labels are Source ingest,
Software demo and presentation capture, Media projects / ingest, Professional
editing, Voice input / ASR, Voice output / synthesis, Voice cloning and design,
Dubbing/localization, Audio engineering, Autonomous director/editor, Visual
generation, Vision and smart video, Motion/2D/3D and simulation, Interactive
stories/player, Review/quality/compliance, Render/publish/distribute, and
Operations/API/agents.

This decision does not accept blueprint prose as new product requirements,
adopt any capability proposal, accept the separate 462 capability-to-cluster
recommendations, or fill the 230 missing exact audit-to-capability traces. It
does not supply obligation-to-surface or executable case mappings, proof
producers, observers, oracles, independent review, Lifecycle admission,
receipts, or phase closure. PDP-0 case and exact surface bindings remain open.

**Source evidence:** `docs/implementation/observations/pdp0-semantic-audit-slices/pdp0-aq-cluster-review-original-001-214.json`
(SHA-256 `d85a982d8bc41c75e45b7f5a74091d341d59d19dc983f11d2c68d3860ede1596`),
`.../pdp0-aq-cluster-review-original-215-428.json` (SHA-256
`20652e073e865244f3d43280bf7ad093af7da5226c132efda274c7395cff93cc`), and
`.../pdp0-501-disposition-crosswalk.json` (SHA-256
`82343cdb98eb123207a0e22f8c3daa3c353cc4041ec2e0d769d4d2c7e0b34c12`).

### PXD-220 — Bound PDP-0 taxonomy recommendations and future-version proposals

**Authority:** The user delegated Media app-owner decisions for this task. This
records a bounded owner disposition; it is not independent acceptance or a
decision by Lifecycle, Tools, Kernel, or an external product owner.

**A–Q taxonomy disposition:** Accept the primary and related cluster labels as
an indexing classification for source-order rows 1–58 and 65–462 of the
462-leaf PDP-0 capability population (456 rows). Defer classification of rows
59–64—`media.profile.discover`, `media.profile.validate`,
`media.capability.discover`, `media.capability.check-declared-options`,
`media.capability.execution.compatibility`, and
`media.health.readiness.inspect`—to a later governed PDP-0 cycle because their
recommendations use a closest-fit cluster without a dedicated A–Q category.
This does not change the six canonical capability meanings, add requirements,
or adopt blueprint target scope. The 428-row original audit disposition in
PXD-219 remains unchanged.

**Current-version scope:** Keep the six PXD-207 definition-extension proposals
`media.recipe.specification.compile`, `media.project.scene.patch-merge`,
`media.quality.audio.content-similarity.assess`,
`media.generate.video.preset.manage`, `media.generate.video.shot-condition`,
and `media.job.schedule.manage` as future-version proposals, not current Media
requirements. Preserve their source records and proposal acceptance cases;
do not promote them into the current-version requirement denominator. Their
previously defined meanings and applicability candidates remain available for
a later governed PDP-0 cycle. This does not defer the separate
`media.master.audio.creative-effect.apply` decision or alter the historical
462-leaf owner-adjudication denominator.

No Lifecycle obligation-deferral records are created: the exact Media
ClosureSurface/obligation membership is not admitted, and gtool requires those
exact identities for a valid deferral. The owner disposition therefore does
not clear PDP-0 closure. The current candidate still has one aggregate surface,
3,990 PDP-0 obligations without case IDs, zero executable PDP-0 L-02 links,
and unresolved exact surface/case bindings. AP-02 contract-distribution and
AP-03 tracked-source-snapshot admission also remain external Lifecycle
prerequisites. No proof producer, observer, oracle, acceptance receipt,
independent review, phase closure, or Delivery readiness is asserted.

**Reviewed recommendation records:**
`docs/implementation/observations/pdp0-semantic-audit-slices/pdp0-aq-capability-review-001-154.json`
(SHA-256 `1d40e81cca1440d1df3b014345d36a236922f8ddd4cfb911907e6b01794899e5`),
`.../pdp0-aq-capability-review-155-308.json` (SHA-256
`078e306341dc7ec44c41514bc9fb2550cf06ee16668e7fe5eda07ca14db4c723`), and
`.../pdp0-aq-capability-review-309-462.json` (SHA-256
`d3ed598b6e3b1c9e36e681585163432d5efa293a1a40774c51670af0e8543bb3`). These
recommendations are classification inputs only and do not establish current
PDP-0 completion, independent acceptance, or closure. The first and third
records explicitly report a stale PDP-0 requirements pin.

### PXD-221 — Defer the creative-effect extension from the current PDP-0 version

**Authority:** The user delegated Media app-owner and approval decisions in
this task. This is a bounded coordinator decision under that delegation; it is
not independent acceptance or a decision by Lifecycle, Tools, Kernel, or an
external product owner.

**Decision:** Defer `media.master.audio.creative-effect.apply` to a later
governed PDP-0 version alongside the six definition-extension proposals already
deferred by PXD-220. Keep its source definition, PXD-207 trace, channel
applicability proposal, and acceptance-case reference intact. Do not count this
extension as a current-version requirement or capability leaf. The current
version remains the 462 historically owner-adjudicated capability leaves; the
source inventory continues to retain all 469 definitions, of which seven are
future-version proposals.

**Basis:** The PXD-218 quality-currentness record reviewed exactly the 462
canonical capability leaves and explicitly excluded all seven definition
extensions. Including the creative-effect extension in the current version
would expand the quality applicability population beyond that reviewed source
cut. Deferral keeps the current-version scope aligned with the reviewed 462-leaf
baseline without changing any capability meaning, requirement, quality
disposition, or source acceptance case. Reconsider the proposal only in a later
governed PDP-0 cycle with its applicable quality and downstream reviews.

**A–Q indexing correction:** On current-source review, remove related cluster P
(`Render/publish/distribute`) from row 371, `media.compose.safe-area`, while
retaining primary cluster D (`Professional editing`). Its current source
meaning is local overlay placement and does not define rendered delivery. This
supersedes PXD-220 only for that one related-cluster label; its other accepted
indexing classifications and the six deferred rows 59–64 remain unchanged.
The correction is recorded in the bounded current-source recheck for rows
309–462; the original recommendation record remains historical input.

PXD-220 remains the source decision for the other six deferred proposals; this
decision supersedes only PXD-220's statement that the separate creative-effect
decision is not deferred. It creates no Lifecycle obligation-deferral record
and supplies no case-to-surface mapping, proof producer, observer, oracle,
receipt, independent review, phase closure, implementation, or Delivery
readiness. PDP-0 closure remains governed by the admitted gtool obligations and
their required proofs.

### PXD-222 — Refresh PDP-0 quality source currentness after PXD-221

**Authority:** The user delegated Media app-owner and approver judgment for this
bounded decision. This is a source-currentness refresh only; it does not create
new semantic review, owner approval, independent acceptance, or an acceptance
effect.

**Decision:** Preserve PXD-216 as the semantic review authority and PXD-218 as
the prior currentness record. Refresh the source pins to the current complete
capabilities file and relevant PDP-0 product and decision inputs, including
PXD-221 and this PXD-222 decision section. The PXD-218 quality cohort remains
462 canonical capability leaves, six quality dimensions, 16 metrics, 2,772
dimension dispositions, and 7,392 metric dispositions. All seven definition
extensions remain excluded. The same three capability/quality/trust/goal joins
remain in scope and unchanged. This refresh does not make a new semantic
judgment about their meaning.

**Boundary:** `NO_NEW_SEMANTIC_REVIEW`; measurement and qualification remain
`NOT_EVALUATED`. No owner approval, independent acceptance, acceptance effect,
implementation verification, phase closure, or release qualification is
claimed. This currentness record does not assert PDP-0 `DEV_COMPLETE` or
acceptance. The source fingerprints and preserved review references are in
`docs/implementation/verification/pdp-38/p0-quality-current-source-review-pxd222.json`.

### PXD-223 — Reconcile PXD-216 currentness after the PXD-221 version deferral

**Authority:** The user delegated Media app-owner and approver judgment for
bounded Media source-currentness decisions. This decision refreshes source
currentness only and does not create semantic approval, owner acceptance,
independent acceptance, or an acceptance effect.

**Decision:** Preserve PXD-216 as the semantic review authority for its exact
20 capability IDs and preserve its original source pins as historical evidence.
The current `capabilities.yaml` file has a different full-file digest after the
PXD-221 future-version deferral, so a source-slice comparison records the
currentness of those same 20 reviewed records against the live file. The exact
20-record projection is identical after canonical YAML parsing and JSON
serialization. The seven PXD-221 proposal records retain their existing IDs and
definitions but change scope status from `TARGET` to `DEFERRED`; they remain
outside the current 462-leaf denominator.
PXD-221 remains the authority for that version disposition.

Refresh the PXD-0 source-currentness consumers that depend on the changed
capabilities and campaign-extension bytes, including the 501-row disposition
crosswalk and its generated A–Q traceability projection. Preserve their row
IDs, source wording, dispositions, joins, recommendation semantics, and
non-acceptance boundaries. The successor reconciliation is
`docs/implementation/verification/pdp-38/pdp0-current-source-reconciliation-pxd223.json`.

**Boundary:** `PXD-216_SEMANTIC_REVIEW_PRESERVED; NO_NEW_SEMANTIC_REVIEW`.
No owner approval, independent acceptance, implementation verification,
runtime admission, qualification, phase closure, or Delivery readiness is
claimed. This currentness reconciliation does not assert PDP-0 `DEV_COMPLETE`.

### PXD-224 — Adopt the first narrated PDP-3 Explorer demonstration edition

**Authority:** The user delegated Media app-owner and approval decisions for
this task and approved the requested changes. This is a bounded Media source
decision; it is not an independent review or a decision by Kernel, Tools,
Lifecycle, or another product owner.

**Decision:** Adopt `media.pdp3.demo-recording.v1` as a versioned, Media-local
PDP-3 completion criterion. For the first edition, require one actual narrated
Experience Explorer capture of the source-owned J-03 corrected-captions
scenario, including its J-01/J-02/J-20 support beats. The seven scene IDs,
source contract, centrally mocked fixtures, captions, capture timeline,
simulation disclosure and file digests are bound in
`.product-experience/pdp-3-product-experience/demo-recording-standard.yaml`
and its referenced evidence bundle. Record that criterion as P3-11 in the
native Media PDP-3 development status; retain the existing 54-surface
denominator.

The J-03 Explorer recording is evidence of the intended simulated experience
only. It is not implementation, a real business receipt, owner acceptance,
independent acceptance, Build recording, semantic equivalence, Lifecycle
closure, film approval, or release qualification. The Build twin remains
`NOT_RECORDED`; semantic equivalence remains `NOT_VERIFIED`.

**Version scope and deferrals:** Defer standalone narrated recordings and rich
Explorer seeds for J-04–J-19 and J-21–J-30 to a later governed version. These
journeys retain their existing source-linked definition oracles; their missing
rich simulation seeds are not reclassified as N/A and do not expand this first
edition's selected scenario. Defer general reusable recorder integration and
external film approval as well. The captured bundle remains internal Discovery
evidence; do not externally publish it without the applicable voice-rights,
privacy, and quality reviews. These source scope deferrals do not create
Lifecycle obligation-deferral records and do not waive any gtool prerequisite
for phase closure.

**Cross-repository boundary:** This adopts Media's source and evidence
requirement for version 1. Kernel/Tools gate migration and Lifecycle gtool
admission remain pending and must be reconciled through their own current source
and proof producer contracts. This decision does not retrofit any other
repository or assert gtool closure.

**Evidence source review:** The capture contains seven ordered scenes; sampled
frames show the actual Explorer projection and persistent simulated/no-live-
operation disclosure. Video/audio metadata, WebVTT scene IDs/timing, and the
bundle checksums are validated separately. The only source pin changed after
capture was `.product-experience/pdp-0-product-truth/capabilities.yaml`:
PXD-220/PXD-221 changed scope on seven future-version capability extensions
from `TARGET` to `DEFERRED`. J-03's transcription, caption, journey and selected
fixture definitions were unchanged. The recording manifest preserves the
capture pins and records the current source revalidation; voice-license and
external publication approval remain unreviewed.

### PXD-225 — Remove an absent archived-channel evidence locator

**Authority:** The user delegated Media repository and product-owner decisions
for this campaign. This is a bounded PDP-0 source-currentness decision; it is
not independent acceptance or a decision by Lifecycle, Tools, Kernel, or an
external product owner.

**Decision:** In the explicitly historical `media.channel.legacy-desktop`
record, remove the evidence locator
`archive/media-desktop-apps/ai-voice-desktop/README.md`. The archived source
tree and repository history contain no such file. Retain the existing
`archive/media-desktop-apps/desktop/README.md` evidence locator and preserve
the channel's `historical-archive`, `archived-source-only`, `NOT_ADMITTED`, and
unsupported-current-channel dispositions. Do not create substitute historical
content or change the channel's applicability, support, licensing, runtime, or
qualification state.

**Currentness:** Preserve PXD-216's semantic review and original source pins as
historical evidence, and preserve PXD-223's capability-slice reconciliation.
PXD-225 binds the current archived-channel source bytes and exact decision
section, verifies that the only source change is removal of the absent locator,
and confirms that the reviewed 20 capability rows remain unchanged. Refresh
only the dependent PDP-0 current-source records and projections. The exact
currentness record is
`docs/implementation/verification/pdp-38/pdp0-current-source-reconciliation-pxd225.json`.

**Boundary:** No PDP-0 capability meaning changes. No owner acceptance,
independent acceptance, implementation verification, runtime admission,
qualification, phase closure, or Delivery readiness is claimed. This
currentness repair does not assert PDP-0 `DEV_COMPLETE` by itself.

### PXD-226 — Select the AUD-SPEC-002 schema-migration extension for the current PDP-0 version

**Authority:** This bounded PDP-0 source-owner decision follows the user-delegated technical source-owner authority recorded in ghatana-lifecycle:docs/engineering/reviews/gtool-critical-2026-10-23/media-aud-spec-002-version-population-root-decision.json (SHA-256 `384026c46cd5dbdcc092daa213a68e00e8502a5b38626a65600c26be2b4f05a1`). It is a source-definition disposition only; it is not independent acceptance or an external product-owner decision.

**Decision:** Supersede PXD-220 only for `media.recipe.specification.compile`. Retain its existing compilation meaning and add the explicitly bounded schema-migration candidate meaning in this source cycle. The other six PXD-220/PXD-221 extensions remain future-version proposals.

**Current meaning:** Ordinary compilation continues to require its normalized semantic graph and reviewable project-plan candidate; it does not require or emit a migration candidate. For an explicitly selected schema-migration intent with exact versioned source specification/schema, exact requested target schema, exact declared supported transformation, and exact compiler-contract version, produce the reviewable version-bound migration candidate and semantic diff alongside the ordinary compile output. Preserve the original source. Bind source, target, transformation, compiler-contract identities and versions, method, provenance, and limits. This is a reviewable specification candidate, not an applied migration or media artifact.

**Fail-closed cases:** Missing, stale, unsupported, lossy, ambiguous, or unknown inputs produce UNKNOWN/UNSUPPORTED or a typed rejection with no migration candidate. Do not infer or substitute schemas or transformations, apply a migration, mutate a project, submit a job, publish content, or cause an external effect.

**Population and preservation:** Keep the 462 historical owner-adjudication and trust records unchanged and in order. Track the current version as a typed 462 historical base plus this one current extension (463 total); track the remaining six extension identities as future proposals (six); retain all seven extension identities and all 469 source capability definitions. The new extension receives separate owner-adjudication and trust rows; it is not inserted into either historical 462-row array. PXD-207 continues to own the exact channel/surface applicability decision.

**Applicability and downstream limits:** The capability is definition-current for this proposed version only. Quality applicability is UNKNOWN pending a separate source-bound quality review; the historical 462-leaf quality review is not extended by this decision. The historical PDP-1 operation/handoff population remains 462; this decision does not create a PDP-1 operation contract, interface binding, implementation, runtime admission, or proof. No applicability, quality, P1, currentness, phase status, owner acceptance, independent acceptance, native closure, release, or runtime outcome may be inferred beyond the exact source rows proposed here.

**Effect:** Source authoring and deterministic local validation only. Canonical source apply remains pending exact review and authorization. PDP-0 status is unchanged; independent acceptance and native proof are not claimed.

### PXD-227 — Extend compile quality applicability from the exact source rules

**Predecessor:** PXD-226 remains the historical decision for the schema-migration source extension. This section supersedes only PXD-226's statement that quality applicability is unknown for media.recipe.specification.compile; it does not change the rest of PXD-226 or any historical quality row.

**Source basis:** Use the source-derived technical choice ../ghatana-lifecycle/docs/engineering/reviews/gtool-critical-2026-10-23/media-aud-spec-002-quality-applicability-root-choice-r01.json (SHA-256 f26831abe430b0f48b5f00e1fcde0ceca4ed70f6dcb109eecf8577d078589228). The prior technical review docs/implementation/observations/pdp0-semantic-audit-slices/AUD-SPEC-002-v7-quality-extension-independent-peer.v2.json (SHA-256 fe1f0d98b7835f12a9aa7e31b511854ae0996e3242ed5866874b4d1cc7381db1) evaluated the V7 source candidate and V1 quality extension docs/implementation/observations/pdp0-semantic-audit-slices/AUD-SPEC-002-quality-extension-source-candidate.v2.json (SHA-256 98e156dc880564b81b2525b756fc7b45318d5aeeb413fcc2ca43797304f51df3). This source successor updates only the extension record's lifecycle status and adds this decision section; it requires its own distinct technical review before adoption. Its exact quality-policy postimage is docs/implementation/observations/pdp0-semantic-audit-slices/AUD-SPEC-002-quality-policy-extension-postimage.v2.yaml (SHA-256 39d66c0dd588bf177f29f721452d657b5f76aebe4b027ac69e3541ec29dade84).

**Applicability:** Add one source-owned current quality-applicability extension row for media.recipe.specification.compile. Preserve all 462 existing owner-quality rows byte-for-byte and in order; the extension yields 463 current rows and retains six future-version proposals. Rights/safety is applicable. The other five quality dimensions and all sixteen metrics are not applicable under the selected exact typed rules.

**Limits:** This applicability decision defines no measurement method, threshold, qualification, acceptance, runtime admission, or phase-status change. Measurement and qualification remain not evaluated; acceptance effect is none. It does not alter PDP-1 or any later phase.

**Effect:** If adopted, this section and the exact quality-policy extension are source-definition changes only. Canonical source apply remains pending a distinct source-owner decision, exact apply authorization, and the repository's guarded two-target CAS. Independent acceptance and native proof are not claimed.

### PXD-228 — Separate retained SDK path identities from retired methods

**Authority:** This bounded PDP-0 migration source-owner decision uses the user-delegated coordinator authority for missing Media source decisions. It clarifies only the exact source observation for `MPSEM-0023-C002`; it does not establish claim parity, owner acceptance, runtime admission, or release.

**Source basis:** The source cut is `.product-experience/interface-parity/operation-parity.yaml#compatibilityRouteFindings` at SHA-256 `5a6e513cc4a04f1d839cfefb57f92d78983f0ffd91557b17361fe4342ee2f2da` and `config/route-manifest.json` at SHA-256 `aadbad036d79f92a3ee17a595bcbb82fd41b0129943726d258ebf81da4fad509`. Every one of the fourteen method/path identities is absent from the exact thirty-route manifest.

**Decision:** Record two separate dimensions for each finding: whether its legacy/candidate path identity remains in source, and whether the corresponding SDK method can dispatch. Six identities remain in source: the retained provider-capabilities path plus the five `index.ts` paths. Five of these methods remain dispatchable; the provider-capabilities method fails closed before transport. The other eight operation-client method identities are retired and fail closed before transport. Their retained audit rows do not make them live client methods.

**Current comparison:** The summary is “Six legacy/candidate SDK path identities remain in source but are absent from the 30-route active manifest; five corresponding methods remain dispatchable and the retained provider-capabilities method fails closed. Eight other operation-client methods are retired and fail closed before transport. None is admitted to the active manifest or parity-accepted.” The row-level identifiers and both dimensions are explicit on all fourteen source findings.

**Disposition:** Keep `MPSEM-0023-C002` `PARTIAL` / not accepted and retain `CLAIM_SPECIFIC_PARITY_NOT_YET_VERIFIED`. The source observation establishes route-identity and dispatch state only. It does not establish semantic equivalence, wire compatibility, operation binding, runtime admission, owner acceptance, or external compatibility.

**Acceptance criterion:** The focused source check resolves all fourteen unique finding IDs, verifies the two classifications and exact `6 retained / 8 retired`, `5 dispatchable / 1 fail-closed retained`, confirms all fourteen exact method/path pairs are absent from the thirty-route manifest, and derives the current comparison text from those counts. The current C002 observation successor preserves the candidate's historical source/value pins and records the live raw UTF-8 target digest with no acceptance or parity promotion.

**Effect:** Source-definition clarification and current-source observation only. The candidate, PDP status, phase matrix, runtime contracts, implementation, and acceptance records are unchanged. Acceptance effect is none.

### PXD-229 — Adopt the source-defined compile quality applicability

**Authority:** This delegated PDP-0 product-owner decision resolves only the
current quality-applicability disposition for media.recipe.specification.compile.
It is based on the already source-applied PXD-227 quality-policy extension and
does not amend PXD-225's historical 462-row review or the PXD-226 capability
meaning, owner, or trust records.

**Source basis:** The exact existing quality-policy row is
.product-experience/pdp-0-product-truth/quality-policy.yaml#ownerQualityApplicabilityCrosswalkExtensions/records/@id=media.quality-applicability-extension.media-recipe-specification-compile.v1.
Its record projection SHA-256 is
74c1ef29f767bb3b2db9028fa5d8c63be00875be3a61edeec81a0e0e2c2a9675.
PXD-227's exact two-target apply is preserved at
docs/implementation/observations/pdp0-semantic-audit-slices/source-amendment-journals/f6feb44574d87a7ee15807b80ac8cf8c95c9ca86ab81ff6c9cddea3ec5799a0a.json
(SHA-256 d35b925bc2545ef6012f53b9f214a40eb0579fb56ea7ee2713a978a74bccce03);
that journal records exact readback for the PXD-227 decision-log and
quality-policy targets. The prepared source-owner decision candidate is
docs/implementation/observations/pdp0-semantic-audit-slices/AUD-SPEC-002-quality-extension-pdp0-owner-decision-candidate.v1.json
(SHA-256 927f66e31d2ae5b4cd74c02214c514f2be4552536cba7bea8d25852f0539bc0a).

**Decision:** Adopt the row's exact source-derived applicability: rights/safety
is APPLICABLE; structural validity, perceptual, intent fidelity, domain
scientific, and delivery compatibility are NOT_APPLICABLE; all sixteen
quality metrics are NOT_APPLICABLE under their exact typed source rules.
Bind the current-version extension owner/trust record to this quality-policy
row. Keep the historical 462 quality rows unchanged and ordered; the extension
remains one separate current-version row, with six future proposals.

**Limits:** Measurement and qualification remain NOT_EVALUATED; no threshold,
measurement method, rights determination, provider qualification, specialist
approval, independent acceptance, runtime admission, PDP closure, or release
claim is made. This updates PDP-0 source definition only and does not alter the
PDP-1 handoff or the PDP-0 phase status/matrix.

**Acceptance criterion:** The focused PDP-0 validator confirms that the current
quality-policy extension row exactly matches this decision and that both
capability-leaf-review references resolve to it; the 462 historical rows remain
unchanged, and measurement, qualification, and acceptance effects remain
unclaimed.

### PXD-230 — Reconcile the current PDP-0 topology denominator to 56

**Authority:** This delegated source-owner decision resolves the stale PDP-0
status denominator from the exact current Media topology. It does not claim
independent acceptance, native closure, implementation completion, or release.

**Source basis:** The canonical topology
`.product-experience/surfaces/media-physical-topology.v1.json` is SHA-256
`a1f524c498fcdbde61f48cc3b8bb589e8803a0007d7b82908d7da81ea9065c9d` and declares
28 physical manifest candidates, 7 compositions, and 21 logical consumers. The
current PXD-207 topology review
`docs/implementation/verification/pdp-38/pdp0-topology-currentness-pxd207-successor-2026-11-16.json`
is SHA-256 `9ccab26113b3439af00b619b16404252c6f06e1eeb0fe69fd91126b1bc083d8a`.
The native surface-denominator validator recomputes 56 unique identities with
no findings. It retains the PXD-207 PDP-0 review rows for
`media.physical.adapters-agent-tools-media` and
`media.physical.adapters-data-cloud-media`.

**Decision:** The current PDP-0 topology denominator is 56: 28 physical
identities, 7 compositions, and 21 logical consumers. All 56 identities remain
in the denominator. The prior phase-status record reports 26 physical
candidates, 7 compositions, and 21 logical consumers (54 total). Its pinned
topology source at the recorded `mainSha` already contains 28 physical
candidates, 7 compositions, and 21 logical consumers (56 total); therefore 54
is a historical status-projection mismatch, not the complete predecessor
identity set. Preserve that status record and its SHA as the predecessor when
the native phase-status producer records the current 56-identity cut. The two PXD-207
physical rows remain source-reviewed with their exact applicability:
agent-tools is support-only N/A; Data Cloud remains applicable as an
integration boundary with three requirement traces and no direct capability
ownership. The exact status preimage is preserved at
`docs/implementation/verification/pdp-38/pdp-0-phase-dev-status.predecessor-pxd230-2026-11-16.json`
(SHA-256 `12bcfe4b180d1156b7f0a3d764e67b75ac386674ae4b78e1cdf584a1dd50fcdf`); its
additive denominator successor with all 56 identities is
`docs/implementation/verification/pdp-38/pdp0-status-denominator-successor-pxd230-2026-11-16.json`.

**Limits:** This reconciles the source denominator only. It does not infer
surface `DEV_COMPLETE`, owner acceptance, independent acceptance, implementation
or runtime admission, qualification, phase closure, or Delivery. PDP-0 remains
`IN_PROGRESS` unless the native readiness producer validates the complete
current source cut, zero outstanding definition tasks, and all required tests.

**Acceptance criterion:** The denominator validator returns 28/7/21/56 with no
findings; the current status successor preserves the exact 54-row predecessor
reference and all 56 topology identities; the generated matrix reports 56 and
source-current pins; and native PDP-0 readiness reports zero tasks before any
`DEV_COMPLETE` status is written.

### PXD-231 — Resolve the three exact AUD-SPEC-020 surface applicability cells

**Authority:** Under the user's existing delegation for Media PDP-0 definition coordination, this delegated assistant decision resolves only the three surface/channel pairs below. It is a source definition decision, not a human signer or owner acceptance. Preserve owner approval and independent acceptance as `NOT_CLAIMED`; preserve implementation and runtime availability as `UNKNOWN`, qualification as `NOT_EVALUATED`, and execution admission as `NOT_ADMITTED`.

**Source basis:** PXD-185 defines the coordinator-authored `AUD-SPEC-020` / `media.rules.manage` proposal and its author/inspect/validate/reuse boundaries. PXD-188 maps the proposed channels to existing consumer topology without asserting support. The current topology at `.product-experience/surfaces/media-physical-topology.v1.json` remains 28 physical manifest candidates, 7 compositions, and 21 logical consumers (56 identities total), as reconciled by PXD-230. Each selected surface below already exists in that denominator.

**Decision:** `media.rules.manage` definition applicability is `APPLICABLE` for exactly these pairs: `media.surface.grpc.stt` via `media.channel.grpc-api`; `media.surface.integrations` via `media.channel.product-integration`; and `media.surface.recorder-orchestrator` via `media.channel.cli`. The protocol-neutral `media.channel.api` remains an umbrella inheriting the gRPC consumer reference; this decision adds no transport. PXD-188's mappings for other surfaces and channels, and its scoped exclusions, remain unchanged. No surface identity or denominator changes.

This resolves definition scope only. It does not assert that a gRPC service, product integration, or CLI command is implemented, available, qualified, or admitted. PDP-1/2/3 contracts and experience remain their own downstream definitions.

### PXD-232 — Select the seven source-derived DEV_ONLY API candidate operations

**Authority:** Delegated technical product-owner decision for source-bounded development API definition. This decision selects the exact seven route/client pairs below for the B10 candidate contract. It is not a release authorization, production API admission, external delivery permission, implementation-completion status, lifecycle receipt, or independent review.

**Source basis:** The existing route implementations are in `launcher/src/main/java/com/ghatana/media/launcher/MediaHttpHandler.java`, `MediaDevDeliveryRoutes.java`, `MediaDevSimulationRoutes.java`, and `MediaDevCreativeOutputRoutes.java`; route permission identities are in `MediaDevOnlyRoutePermissions.java`; the exact TypeScript request/result projections are in the named `libs/audio-video-client/src/` clients. These are source-observed implementation contracts on `main`; they were not present as a seven-row canonical API/SDK crosswalk at the baseline.

**Decision:** Define exactly these seven DEV_ONLY route operations and their one-to-one SDK methods:

| API operation ID | HTTP method and path | SDK method |
| --- | --- | --- |
| `media.dev.http.createProjectRender` | `POST /dev/v1/projects/{projectId}/renders` | `MediaDevOnlyRenderExportClient.renderProject` |
| `media.dev.http.getProjectRender` | `GET /dev/v1/projects/{projectId}/renders/{renderId}` | `MediaDevOnlyRenderExportClient.getRender` |
| `media.dev.http.createExport` | `POST /dev/v1/exports` | `MediaDevOnlyRenderExportClient.createExport` |
| `media.dev.http.getExport` | `GET /dev/v1/exports/{requestId}` | `MediaDevOnlyRenderExportClient.getExport` |
| `media.dev.http.cancelLocalJob` | `POST /dev/v1/jobs/{jobId}/cancel` | `MediaDevOnlyJobCancellationClient.cancelJob` |
| `media.dev.http.getSimulation` | `GET /dev/v1/simulations/{simulationId}` | `MediaDevOnlySimulationClient.getSimulation` |
| `media.dev.http.getCreativeOutput` | `GET /dev/v1/creative-outputs/{outputId}` | `MediaDevOnlyCreativeOutputClient.getCreativeOutput` |

The candidate API contract must preserve exact request/response DTOs, host-derived tenant/principal scope, route permissions, immutable artifact/version binding, request identity/replay rules, typed negative outcomes, and operation-specific finality as source-defined. Simulation results remain simulated output, not measurement evidence. A returned export observation is confirmed only when its validated destination receipt sets `ackState=DELIVERED`; pending or ambiguous results remain nonfinal/UNKNOWN. Local cancellation is confirmed only by `outcome=CONFIRMED` and a CANCELLED job readback.

**Explicit exclusions:** This selection does not add the artifact-content helper route, other render/export/cancellation methods, simulation or creative-output POST routes, route siblings, or any other `/dev/v1` endpoint to the seven-operation count. Their existing source behavior is not promoted, aliased, or changed by this decision. The production `config/route-manifest.json` and `contracts/openapi/media.yaml` operation population and all lifecycle/phase denominators remain unchanged.

**Acceptance boundary:** The exact seven-row contract and PDP-2/PDP-3 crosswalk may be authored and checked as a candidate-only source increment. All seven remain `DEV_ONLY`, loopback/development-profile scoped, and `NOT_ADMITTED` to production. No external delivery, deployment, qualification, implementation-complete status, PDP status, phase status, denominator, closure, or proof claim is authorized here.

### PXD-233 — Bind the source-backed DEV_ONLY CLI cancellation claim

**Authority:** Technical product-owner source decision under the user's explicit direction to own this product/repository and the existing delegated Media source-owner authority on `media.channel.cli`. This binds one current PDP-0 source claim. It is not independent acceptance, provider qualification, channel admission, or release authority.

**Exact scope:** `.product-experience/pdp-0-product-truth/applications-channels.yaml#/channels/@id=media.channel.cli/ownerCliDefinitionContract/remoteCancellationRule/scopeStatus` currently states: `OWNER_DEFINED_CLI_COMMAND_SEMANTICS; a host-configured source-bound CLI command now exists; production-host identity and qualification, provider-stop execution, and runtime admission remain NOT_ADMITTED.`

**Source basis:** At `ghatana-media/main@1fac6efa7`, `libs/audio-video-client/package.json` exports `ghatanamedia-api-dev` (SHA-256 `96ea44718ad074c1a9e79d59d1cbaa53187f8a650ce2fa537e60e93ec472a754`); `src/cli-dev.ts` dispatches its entrypoint to `runLocalDevelopmentCli` (SHA-256 `35f29074f99e84b6eea4427e9addfe53ed0a29075cba7dcf64d935e3a03db06b`); and `src/cli.ts` defines the loopback-only local-development `job cancel` command and request binding (SHA-256 `34f561247ba832257793be62a9015a99657f91c28ea067e187d201fc8fe9778b`). The PDP-3 local-development command registry and source crosswalk bind that command to the DEV_ONLY cancellation route; PXD-232 separately selects the exact `POST /dev/v1/jobs/{jobId}/cancel` API candidate. `tests/media-cli-local-development-command-source.test.mjs` passed 1/1; the focused `ghatanamedia-api-dev local-development executable` tests in `libs/audio-video-client/src/cli.test.ts` passed 19 tests (63 unrelated cases deselected).

**Decision:** The exact `scopeStatus` sentence above is source-accurate for the host-configured local-development CLI. Bind it to this decision using `sourceDecisionRef: .product-experience/decision-log.md#PXD-233`. The command requires a loopback endpoint and short-lived DEV_ONLY token scoped to the exact dev profile, tenant, principal, and permission; the host verifies token signature and current authority. Its explicit `job cancel` invocation uses a stable request ID and the selected version fence. Ctrl-C only interrupts local waiting; a durable cancellation-request receipt does not prove provider termination or job finality, and ambiguous results reconcile the same request identity.

**Negative acceptance criteria:** This decision does not admit a user-facing/production Media CLI, production host identity, provider-stop capability, non-local endpoint, live external effect, or runtime. Keep `executionAdmission: NOT_ADMITTED`, CLI `runtimeAvailability: UNKNOWN`, and the existing non-admission/qualification states unchanged. No production or independent-owner approval is inferred from code or the focused tests.

### PXD-234 — Resolve the exact 230-row PDP-0-07 case-fit review

**Authority:** Technical product-owner source decision under the user's explicit direction to own product and repository decisions. This resolves only whether each row needs an additional feature-specific PDP-0 acceptance case beyond its current canonical capability result. It is not owner acceptance, independent review, phase completion, implementation proof, provider admission, or release authority.

**Source basis:** The exact 501 source identities and their unchanged feature/acceptance text remain in `docs/implementation/observations/pdp0-semantic-audit-slices/pdp0-501-disposition-crosswalk.json`. Its 230 current rows previously projected as `REVIEW_REQUIRED_PARENT_CASES_ARE_NOT_FEATURE_SPECIFIC`. Each now carries an exact `pdp0CaseFitDecision` linked to this decision. The decision preserves the 501-row denominator and every existing `disposition` value.

**Decision:** Resolve the 230 rows in seven source-bound categories, recorded per audit ID in the existing crosswalk:

| Category | Rows | Product-definition effect |
| --- | ---: | --- |
| `NARROW_TO_CURRENT_P0_RESULT` | 53 | Retain the current capability result as PDP-0 meaning; carry additional feature detail in the exact existing downstream handoff. |
| `P0_BASE_RESULT_WITH_RESIDUAL_HANDOFF` | 12 | Retain only the demonstrated base PDP-0 result and keep each precisely named residual open in its downstream handoff. |
| `EXACT_P0_CASE_FIT_CONFIRMED` | 2 | Bind only the exact current acceptance cases recorded for the source row. |
| `P0_FEATURE_CASE_ADDITION_NOT_REQUIRED` | 139 | Keep the feature's existing PDP-0 capability/requirement binding; a further feature-specific PDP-0 case is unnecessary to state that result. This is not inapplicability or feature completion. |
| `EXACT_P0_CASES_ADDED` | 16 | Bind the row to the new source cases recorded in `pdp0EvidenceRefs`; every case anchor resolves to its named current requirement. |
| `CURRENT_VERSION_SCOPE_DEFERRED` | 2 | Defer the proposed positive synthetic-voice-design profile (`AUD-CLONE-006`) and time-stretch/pitch-shift operations (`AUD-DSP-013`) from this current PDP-0 scope. Preserve authorized speaker cloning and sample-rate conversion as their existing, separately defined operations. Do not create new stable capability IDs in this decision. |
| `EXTERNAL_INPUT_REMAINS_UNKNOWN` | 6 | Preserve the exact authority handoff and unavailable/blocked/UNKNOWN behavior until genuine rights, legal, security, key-owner, or other named external evidence is supplied. |

The source deltas add cases for streaming ASR partial/final updates and opaque diarization; project actor/lock/library/review/comparison boundaries; exact artifact relink and named-recipient share; reconnect-only session state; voice evidence-reference and likeness non-enrollment; scene-text observation without legal clearance; decoded synchronization-profile evaluation; export-only interchange; and separate image/video correction. Row-level evidence references identify the exact applicable cases. Additional details stay in each source row's downstream handoff. Current exposure scope does not imply white-balance, contrast, or saturation operations; presentation-only workspace layout does not imply project mutation; external plugin execution remains unavailable absent security and rights input; and an egress case applies only when an operation actually sends data externally.

**Limits:** Historical source wording remains verbatim and every audit ID stays in the denominator. `ownerApproval` and independent acceptance remain `NOT_CLAIMED`; P0-010 remains `NOT_PERFORMED`; PDP-0 remains `IN_PROGRESS` until its other applicable source-review and task gates pass. This decision does not close PDP-1/2/3 handoffs, qualify quality metrics, authorize external providers, admit runtime effects, assert Build verification, or authorize Delivery. External-input rows remain blocked for the affected operation only.

**Acceptance criterion:** The crosswalk validator verifies all 230 exact row decisions and every referenced case anchor; the AQ projection reports zero rows awaiting this family-case semantic-fit decision while preserving 501 audit IDs, the existing 462 capability-leaf denominator, and the separate post-PDP/family-scope counts; the source-currentness report keeps P0-07 bounded to these row decisions and preserves all unrelated acceptance, definition, implementation, external, closure, and release gates.

### PXD-235 — Bind exact storyboard plans, scene graphs, and timeline snapshots

**Authority:** Delegated technical product-owner decision under the user's explicit direction to own Media product and repository decisions. This resolves only the logical storyboard reference and timing semantics. It is not independent PDP acceptance, an owner receipt, source-rights approval, renderer qualification, runtime admission, or release authority.

**Source basis:** PDP-0 defines a ScenePlan as narrative/visual intent with timing, references, controls, narration, and transitions, and says intent is not permission or proof of model behavior. PDP-1 defines exact tenant/project/version identities for ScenePlan, SceneGraph, ProjectRevision, and Timeline; `save-storyboard-revision` requires `scenePlanRef`, 1–256 unique `sceneRefs`, and `timelineRef`, and requires an exact append target, compare-and-set, and owner receipt. PDP-2's `OrderedScene` binds an exact scene version, order, source versions, half-open interval, and continuity disposition; its transitions bind exact adjacent scene versions in one timebase. PDP-3 keeps reorder local to the draft and saves append-only. The current source-free `StoryboardPlanner` preserves an explicitly authored order and exact rational STORY intervals and remains a local draft candidate.

**Decision:** One immutable ScenePlan edition has a non-empty ordered scene list. Its `sceneRefs` list has exactly one unique canonical SceneGraph version for each planned scene, in that scene list's order; reference position is the mapping, and no interval-based sorting or implicit scene matching is permitted. Each SceneGraph is in the same trusted tenant and project as the ScenePlan. `timelineRef` identifies one exact immutable Timeline snapshot in the exact ProjectRevision bound to the plan; its wire `semanticVersion` maps one-to-one to the canonical `semanticVersionId`. The ScenePlan-to-Timeline association is contextual: it does not insert or mutate timeline graph nodes, or claim that a SceneGraph is a Timeline scene/clip. The plan's expected ProjectRevision is an exact immutable revision and the timeline snapshot must be a member of that revision. Saving appends the exact ScenePlan edition with its exact graph/timeline references; it does not advance the project head or substitute a newer revision.

Scene and shot `order` is explicit editorial/narrative order and is independent from rational STORY time. Scene and shot intervals are exact, half-open, positive-duration intervals in one declared STORY timebase; a shot interval must be contained in its parent scene interval. Authored gaps and overlaps are preserved as timing facts: a gap does not imply blank output or duration fill, and an overlap does not imply a transition, compositing, priority, or render order. A transition must be explicit, versioned, and bound to the exact adjacent SceneGraph versions and the same rational timebase. No source-to-story conversion is inferred. These references and intervals remain plan intent; they do not establish source rights, continuity truth, or renderability.

**Negative acceptance cases:** reject missing, extra, duplicate, detached, cross-tenant, cross-project, wrong-version, or reordered scene references; reject a timeline outside the plan's exact ProjectRevision; reject stale project-head or parent-version writes without choosing a newer target; reject scene order inferred from intervals, clock-domain/rate mismatch, invalid or unrepresentable intervals, and shots outside their scene; never fill gaps, resolve overlaps, infer transitions, or map SceneGraph identity to Timeline graph nodes implicitly. Missing, stale, revoked, or unknown source rights continue to block source consumption. Reorder after persistence creates a new ScenePlan edition; prior editions and Timeline snapshots remain immutable.

**Limits:** The decision completes logical source binding only. Durable plan CAS/receipt implementation, independent PDP-1/PDP-3 review, trusted source-rights authority, genuine reviewer authority, generation/provider qualification, renderer readiness, and runtime admission remain separate obligations. Existing DEV_ONLY behavior remains non-admitted and local storyboard preparation remains non-persisted/non-renderable unless separately proven.

### PXD-236 — Bind the DEV_ONLY storyboard save interaction and route

**Authority:** Delegated technical product-owner decision under the user's explicit direction to own Media product and repository decisions. This records one source-bound development route and component action binding for the existing `media.action.save-storyboard-revision` / `media.operation.action.save-storyboard-revision`. It is not independent PDP acceptance, a capability grant, source-rights or reviewer authority, a production API decision, runtime admission, or release authority.

**Source basis:** PDP-1's existing owner wire record `media.owner-action-wire.save-storyboard-revision.v1` supplies the request envelope and requires the `media_action_save-storyboard-revision` payload (`scenePlanRef`, 1–256 unique `sceneRefs`, `timelineRef`). PXD-235 defines the exact one-to-one ordered ScenePlan/SceneGraph binding and exact Timeline snapshot in the bound ProjectRevision. PDP-2 `media.component.storyboard` already models exact plan/revision/timeline values and empty versus non-empty state but omits its existing save action from the typed action list. PDP-3 `media.view.arrange-scenes` and `media.action.save-storyboard-revision` already define the user-visible append-only effect, exact receipt, explicit confirmation, guards, and unknown-outcome recovery, but leave the DEV_ONLY transport and visibility binding unresolved. The DEV_ONLY project host has a project-scoped `/dev/v1/projects/{projectId}` route family and the explicit `MEDIA_PROJECT_TIMELINE_DEV_ENABLED` gate.

**Decision:** Bind the save action to `POST /dev/v1/projects/{projectId}/storyboard-plans`, scoped to the exact project. Its request is the existing PDP-1 owner-action wire envelope and payload without a second schema. The path project, exact target, ScenePlan, every SceneGraph reference, Timeline reference, expected project revision, expected parent version, authenticated host tenant/principal, and current host-resolved workspace must agree. Tenant, principal, and workspace come only from the authenticated host context, never from caller-supplied body fields. The route is visible only in the DEV_ONLY project host when `MEDIA_PROJECT_TIMELINE_DEV_ENABLED=true`; absent or unverified current actor/capability, workspace, exact reference, source-rights, or project/revision authority leaves it unavailable and produces a truthful denial, unavailable, conflict, or UNKNOWN result without source-content reads, writes, or render dispatch.

The UI exposes `media.action.save-storyboard-revision` only for a non-empty ordered storyboard whose exact `scenePlanRef`, 1–256 unique position-matched `sceneRefs`, and `timelineRef` are present and validated against the bound ProjectRevision. Before dispatch it presents the exact tenant/workspace/project, ScenePlan edition, ordered SceneGraph versions, Timeline snapshot, expected project revision and parent version, append-only effect, and required rights/capability state; explicit confirmation binds these values and the request identity. The host rechecks current source rights and trusted scope immediately before persistence, then appends one immutable edition under exact project-head and plan-parent CAS and returns/readbacks the exact stored edition and durable receipt. The project head and Timeline graph do not change. An exact same-request/same-payload replay returns the original receipt; changed payload or identity under that request key is denied as an idempotency conflict. An unknown append outcome is reconciled by the same request identity before retry; no newer revision or target may be substituted.

This route is a DEV_ONLY candidate binding, not an assertion that its runtime implementation or required authority is present. It is excluded from the production OpenAPI and production route manifest. The persisted receipt is a DEV_ONLY store receipt, not a human approval or independent acceptance. It does not expose review, model generation, source-byte access, rendering, delivery, release, or production admission.

**2026-12-12 input-contract correction:** The original save payload carried only exact ScenePlan, SceneGraph, and Timeline references, while `StoryboardPlanner.prepare` and PDP-2 `media.component.storyboard` require an authored SceneBrief, ordered scene and shot specifications, one exact STORY timebase, and explicit transition specifications to construct the immutable edition. The route cannot derive those values from SceneGraph metadata or a Timeline without violating PXD-235. Extend the existing `media_action_save-storyboard-revision` payload with the source-owned `authoredDraft` object: exact ProjectRevision, brief identity/purpose/narrative/references, ordered scene and shot intents/intervals/references, exact STORY clock, and versioned transition specs. Scene array position must equal `sceneRefs` position. The same request carries the exact target and expected parent/revision, confirmation digest, and request identity. The route prepares, validates, rechecks rights, binds, and atomically appends that exact authored draft under the existing project-head/plan-parent CAS. This does not add a second route, operation identity, public API, or renderer admission. Confirmation digest is SHA-256 of canonical UTF-8 JSON for the request excluding `explicitConfirmation`; the result returns the persisted edition, exact bound references, observed time, and durable DEV store receipt reference/digest. `authoredDraft` uses the existing PDP-2 `CompositionTimebaseRef`, `HalfOpenRationalInterval`, and `VersionedTransitionSpec` definitions. Unknown, missing, stale, revoked, or unavailable authority still refuses append.

**Additional authored-draft negatives:** reject missing or extra authoredDraft fields, mismatched ProjectRevision or ScenePlan identity, reordered or incomplete scene lists, duplicate scene/shot/reference/transition identities, invalid or mixed STORY timebases, nonpositive or unrepresentable intervals, shots outside their scene, caller-asserted validated continuity without an authoritative result, and transitions that do not identify adjacent exact ordered SceneGraph versions. Preserve authored gaps and overlaps without filling, transition inference, composition priority, or render order. Rights checks cover exact artifact versions referenced by the brief, each scene and shot, and the bound SceneGraph metadata before append and immediately before its effect boundary.

**Negative acceptance criteria:** deny an empty plan; missing, extra, duplicate, detached, reordered, cross-tenant, cross-project, wrong-version, unresolved, or unavailable scene references; a Timeline snapshot outside the bound ProjectRevision; a path/body project mismatch; caller-supplied or mismatched tenant/principal/workspace; missing, stale, revoked, denied, conflicting, or unknown rights/capability/identity; absent explicit confirmation; stale project head or parent version; conflicting reuse of request identity; and missing, partial, or unknown authority/readback. These cases must not read source bytes, append any row/receipt, mutate a project or timeline graph, dispatch render, or report success. Empty local state has no persisted ScenePlan edition. No route is added to production OpenAPI/route manifests by this decision.

### PXD-237 — Bind the DEV_ONLY J-01 project-list query

**Authority:** Delegated Media technical product-owner decision, grounded in PXD-054/PXD-055 and the existing DEV_ONLY project host. This binds the development transport for the already-defined read-only list operation; it is not independent PDP-1/PDP-3 acceptance, a Shared membership grant, production admission, or release authority.

**Source basis:** PDP-1 `media.operation-slice.list-projects` defines the exact tenant/principal/workspace-scoped query, result fields, opaque page-token binding, snapshot semantics and negative cases. PDP-3 J-01 step J01-2 binds `media.view.find-projects` to that operation as a passive canonical query with no action dispatch. The existing project host already exposes owner-scoped `/dev/v1/projects` create and inspect routes under signed DEV_ONLY identity and an explicit development feature gate.

**Decision:** Bind the DEV_ONLY `media.view.find-projects` query to `GET /dev/v1/projects?workspaceId={workspaceId}[&pageToken={opaqueToken}]`. The host derives tenant and principal only from the verified DEV_ONLY identity. It accepts the selected workspace ID only after matching it to the host-authorized DEV_ONLY workspace for that exact tenant/principal. The response uses the PDP-1 `media.operation-slice.list-projects` result schema without extra fields: the exact scope tuple, server-computed query fingerprint, point-in-time snapshot reference and observation time, metadata-only authorized project summaries, and an opaque next-page token when more rows remain. Each continuation is bound to the same tenant, principal, workspace, query and snapshot; expired, invalid, or cross-scope tokens return the source-defined unknown observation. Selecting a returned project performs the existing exact owner-scoped inspect read before opening it. Empty results describe only the observed workspace snapshot and never prove global absence. No artifact bytes, membership directory, or cross-workspace discovery is exposed. The owner wire request contains only `workspaceId` and optional `pageToken`; this binding adds no server-side free-text search term. A client-side search may filter only results observed in the bound snapshot and must retain an explicit partial-page state while more rows remain.

The route exists only in the DEV_ONLY project host when its current `dev` profile, verified local identity, PostgreSQL loopback configuration and explicit project-timeline feature flag all pass. It remains outside production OpenAPI and route manifests; PDP-1/PDP-3 `runtimeAdmission: NOT_ADMITTED` and `executionAdmission: NOT_ADMITTED` remain unchanged.

**Negative acceptance criteria:** reject missing or invalid trusted identity, caller-supplied tenant/principal overrides, unauthorized workspace, malformed query/page token, and a page token from a different tenant, principal, workspace, query or expired snapshot. Do not return unauthorized projects, infer absence outside the requested scope, expose artifact/source content, or dispatch a mutation. If current workspace authority or the requested snapshot cannot be established, return the source-defined unknown/unavailable observation without partial results.

**Limits:** This is a DEV_ONLY transport binding for the existing owner-defined query. It creates no production route, no Shared identity or workspace-membership substitute, no project-policy provider, and no formal PDP review or phase-closure claim.

### PXD-238 — Bind the Agent Tool to canonical cross-modal analysis

**Authority:** Delegated Media technical product-owner decision under the user's explicit direction on 2026-11-25: “you figure that out, if not there decide and use proper and appropriate binding.” This resolves the exact tool-to-operation meaning and the missing request/result adapter semantics. It is not independent PDP acceptance, runtime admission, provider/model selection, qualification, or release approval.

**Source basis:** PDP-0 `media.multimodal.analyze.cross-modal` defines source-grounded analysis across declared authorized modalities, with existing creator/editor/reviewer actors, required delegated authority, no inferred provider/default, and typed source-grounded output. The owner-defined `media.channel.agent` contract already limits the host to exact Media operations and requires trusted host tenant/principal/workspace context without privilege elevation, while the leaf adjudication had marked this channel outside scope. PDP-1 `media.operation.capability.media-multimodal-analyze-cross-modal` already requires one exact `authorized-media-artifacts` version and one `analysis-request`; its inline request schema contradicted the referenced typed input by making `criteria` optional and empty. The typed input requires dimensions plus exact subject, method, profile, configuration digest, and purpose references. PDP-1's canonical result allows one typed output on `SUCCEEDED`, no outputs on `REJECTED` or `UNKNOWN_OUTCOME`, and requires provenance. The canonical `media.operation.job.submit.v1` receipt supplies an owner-issued `jobId`; the generic `inspect-job` projection is not itself an external-effect finality receipt. PDP-2 already pointed `av.multimodal-inference` at this operation but exposed noncanonical vision/transcription toggles, mode, sampling, language and inline result semantics. PDP-3 and the handler remain explicitly not admitted.

**Decision:** `av.multimodal-inference` means the canonical cross-modal analysis operation, not vision-only observation and not a composition of independent child outputs presented as cross-modal success. The leaf applies to `media.channel.agent` only as a mediation route for a verified creator, editor, or reviewer acting under a current, exact delegated grant. The agent receives no independent actor role or authority. The host supplies the authenticated tenant, principal, workspace, delegation and invocation identity; the user cannot override them in tool arguments.

The tool request has exactly PDP-1 `input1` (`authorized-media-artifacts`, including `artifactId` and immutable `versionId`) and `input2` (`analysis-request`, including required `dimensions` and `criteria`). Criteria carry exact `subjectRefs`, `analysisMethodRef`, `profileRef`, `configurationDigest`, and `purposeRef`; optional source range, region/channel and uncertainty references retain their PDP-1 meanings. The adapter constructs the empty canonical `parameters` object and derives the canonical idempotency key as `agtool-` plus lowercase SHA-256 hex of the UTF-8 invocation ID, within the existing durable tenant/principal/tool/payload claim. The exact immutable version ID is preserved; no latest alias or unrelated content digest may replace it.

Each reference must resolve in current owner-authoritative sources and be authorized at the effect boundary. The requested dimensions must resolve to at least two distinct supported modalities in the exact source artifact. Dimension, method and profile values remain opaque references in PDP-1; this decision creates no modality vocabulary, profile catalog, provider/model default, language default or silent fallback. The requested profile and its configuration digest must match a currently admitted server profile before dispatch. If the required reference resolution or profile admission is unavailable, the tool rejects before dispatch and remains unavailable.

On `ACCEPTED`, return only the canonical submission receipt: its exact owner-issued `jobId` becomes the tool `operationId`, and its `requestId`/fingerprint and exact `inspect-job` status query are preserved. On `SUCCEEDED`, preserve the canonical result with exactly one source-grounded output artifact version, provenance, uncertainty and the declared status fields; `completedAt` equals its `observedAt`. A known terminal canonical rejection maps to `FAILED` only with the exact `REJECTED` result and no output. The canonical terminal result itself is retained as the result evidence; no separate `finalityEvidenceRef` or error code is invented. `attemptId` is optional and is returned only if the owner-authoritative result supplies that exact identity. Any uncertain dispatch/result/finality maps to `OUTCOME_UNKNOWN` with no success payload and must reconcile by the same idempotency key before retry. Partial success, inline summary/segments/confidence, and inferred component metadata are not supported by this binding.

**Negative acceptance criteria:** do not dispatch for missing, stale, wrong-tenant or unauthorized artifact versions; absent/expired/revoked delegation; mismatched host principal, tenant or workspace; missing, unresolved or denied dimensions, subject, method, profile, configuration digest or purpose; dimensions resolving to fewer than two supported modalities; unqualified profile/configuration; unsupported combinations; or legacy `mediaArtifactId`, mode, sampling, language and modality-toggle fields. Never substitute a provider/profile, treat a single VISION child as cross-modal success, fabricate a partial result, expose an output without exact provenance, or retry an unknown effect under a new request ID.

**Limits:** PDP-0/1/2 source meaning is now explicit for this tool binding; their independent reviews and phase status remain unchanged. PDP-3 experience review, adapter implementation, verified host integration, profile/provider qualification, durable canonical result/readback and execution admission remain open. `executionAdmitted` and runtime disposition stay `false` / `NOT_ADMITTED` until those exact obligations pass.

### PXD-239 — Define source-grounded cross-modal result content

**Authority:** Delegated Media technical product-owner decision under the user's explicit direction on 2026-11-26 to determine and apply the appropriate binding. This resolves the result artifact's P1 content contract only; it is not independent PDP acceptance, runtime admission, profile/provider selection, qualification, or release approval.

**Source basis:** PDP-0 `media.multimodal.analyze.cross-modal` requires reviewable source-grounded relations, modality-specific evidence and provenance, scoped uncertainty, and UNKNOWN/unavailable when linkage, evidence, uncertainty, qualification, rights, or finality is unknown. PXD-238 binds `av.multimodal-inference` to that operation and requires one exact result artifact version with provenance and uncertainty, but the P1 output type previously defined only an immutable artifact pointer. No existing cross-modal result-content schema or content-schema registry was present.

**Decision:** Define `media.multimodal.result-content.cross-modal.v1` within the existing PDP-1 output-type definition and bind every pointer of this output type to that exact `contentSchemaRef`. A successful artifact contains either profile-defined claims or an explicit UNKNOWN/ABSTAINED result with reason references. Each claim uses an exact opaque `claimRef`, an exact dimension-to-source/evidence mapping, and a scoped uncertainty record with explicit evidence disposition, evidence references, limitations, and reasons. `claimRef` must resolve under the exact admitted profile and analysis method, and `uncertainty.scopeRef` must equal that exact `claimRef`. REPORTED claims require PRESENT evidence and a QUANTIFIED or QUALITATIVE uncertainty assessment. UNKNOWN or ABSTAINED claim, uncertainty, or evidence states require reason references. If no claim can be reported, an empty `claims` array is valid only with UNKNOWN/ABSTAINED result disposition and reason references; no synthetic claim is created.

For the cross-modal analyze operation, every claim's `dimensionEvidence` key set must equal the exact requested `input2.payload.dimensions` set. The current owner-authoritative resolver must establish that those exact dimensions resolve to at least two distinct supported modalities in the exact immutable `input1` artifact version before success. Schema property count alone does not establish this join. Claim vocabulary and claim meaning remain defined only by the exact admitted profile/method references; this decision creates no modality/provider/profile default, relation or metric taxonomy, numeric confidence threshold, or calibration claim.

**Limits:** This closes the P1 content definition gap and updates its P2 result consumer. It does not qualify any profile, establish that a producer validates or stores the referenced content, implement runtime resolution/readback, or change independent review, acceptance, closure, `NOT_ADMITTED`, or release status. PDP-3 consumers and runtime implementation remain pending their owning work.

### PXD-240 — Bind optional multimodal artifact metadata assertions

**Authority:** Delegated Media technical product-owner decision under the user's explicit direction to determine and apply the appropriate `av.multimodal-inference` binding. This resolves only the mapping of optional PDP-1 artifact metadata into the PXD-238 canonical request; it is not independent PDP acceptance, runtime admission, source-rights approval, qualification, or release authority.

**Source basis:** PXD-238 binds `input1` to one exact `artifactId` and immutable `versionId`. The PDP-1 `media.typed-input.authorized-media-artifacts` schema additionally allows optional `sourceRef`, `declaredMediaType`, and `declaredByteLength`; the canonical `CanonicalOperationBinding` selects the artifact by ID and version and has no fields for those declarations. Silently dropping these optional declarations could hide a mismatch, while treating them as identity or trusted metadata would exceed their source meaning.

**Decision:** The canonical artifact selector remains the exact `(artifactId, versionId)` pair. Optional `sourceRef`, `declaredMediaType`, and `declaredByteLength` are untrusted consistency assertions about that selected version. When present, `sourceRef` must resolve through the current owner-authoritative artifact resolver to the same exact artifact and version; the declared media type and byte length must equal the current owner-authoritative metadata for that version. They are never authority, identity substitutes, operation parameters, or replacements for authoritative metadata. The request adapter preserves each supplied assertion alongside the canonical binding for the resolver and never forwards it in `CanonicalOperationBinding` or `parameters`. The runtime must verify every present assertion before dispatch; a mismatch, missing resolution, or UNKNOWN resolver outcome rejects pre-dispatch without an effect. When an assertion is absent, the resolver still obtains metadata from the exact selected version and does not infer a value from the request.

**Negative acceptance criteria:** never accept a source reference that resolves to a different artifact/version; never trust caller-declared type or length, use them to select alternate bytes, or copy them into provider parameters; never ignore a supplied assertion at runtime; and never dispatch when comparison is denied, mismatched, or unknown. This decision creates no media-type vocabulary, alternate artifact identity, provider profile, or runtime admission.

**Limits:** The local request mapper may preserve these assertions, but the current handler still does not invoke the mapper and the required owner-authoritative resolver is not composed. `MULTIMODAL_NOT_ADMITTED`, PDP-3 status, independent reviews, qualification, and release status remain unchanged.

### PXD-241 — Bind the cross-modal Agent Tool experience to J-25

**Authority:** Delegated Media technical product-owner decision under the user's explicit direction to determine and apply the appropriate `av.multimodal-inference` binding. This resolves the PDP-3 tool-to-journey mapping and observable outcome semantics only; it is not independent journey acceptance, runtime admission, provider/profile qualification, or release approval.

**Source basis:** PXD-238 binds `av.multimodal-inference` to the canonical cross-modal analysis operation and defines exact actor, request, receipt, result, failure, and reconciliation semantics. PXD-239 defines the typed source-grounded content carried by the exact result artifact. PXD-240 defines how optional artifact metadata assertions are checked. PDP-3 J-25 is the existing "Agent or product integration with bounded delegated Media action" journey; its `media.channel.agent` contract requires trusted host context, exact operation binding, canonical typed result/error, and no agent privilege elevation. The tool registry still had this operation meaning but left its exact journey binding pending.

**Decision:** Bind this tool to J-25 through `media.channel.agent` on the registered `media.surface.agent-tools` surface. The acting person is an authorized creator, editor, or reviewer; the agent is only a mediator under that person's current exact delegated grant. The host supplies tenant, principal, workspace, delegation, and invocation identity. The request is exactly the P2 `media.agent-tool-contract.multimodal-inference.v1` input: one immutable authorized artifact version and one analysis request with explicit dimensions and required subject, method, profile, configuration-digest, and purpose references. Optional range, region/channel, uncertainty, and artifact-metadata assertions keep their PXD-238/PXD-240 meanings. No modality, provider, model, language, sampling, profile, or configuration default is displayed or inferred.

The experience exposes only these outcomes: pre-dispatch denial/unavailability with no operation or result identity; `ACCEPTED` with the canonical owner-issued job ID, request identity/fingerprint, and exact status query but no output; `SUCCEEDED` with the canonical result and its single source-grounded artifact version, provenance, uncertainty, and `media.multimodal.result-content.cross-modal.v1` content; `FAILED` only for the canonical terminal `REJECTED` result with no output; and `OUTCOME_UNKNOWN` with no success payload, reconciled under the same request identity before retry. The tool must not present a single-modality child, partial result, inline summary, or model confidence as cross-modal success.

**Negative acceptance criteria:** no call proceeds without current host identity/delegation, exact artifact-version rights and metadata resolution, at least two distinct supported modalities, current subject/method/profile/configuration/purpose resolution, and qualified profile admission. Unknown or denied preconditions remain unavailable without dispatch. Never elevate the agent to an actor, accept caller-supplied trusted context, infer a default profile/provider, or convert an unknown effect into success or a new-request retry.

**Limits:** The PDP-3 tool-to-J-25 semantics are now source-defined, but independent J-25/agent-channel review, scenario acceptance, agent-channel transport equivalence, owner-authoritative resolvers, durable result readback, profile qualification, and runtime admission remain open. `executionAdmitted` remains `false`; the current handler remains `MULTIMODAL_NOT_ADMITTED`.

### PXD-242 — Bind the production CLI job-list operation

**Authority:** Delegated Media technical product-owner decision under the user's explicit 2026-11-26 direction to make the necessary `media.dev.structured-cli` decision and source updates. This resolves the CLI operation binding and request/result contract only; it is not independent PDP acceptance, production-host identity proof, runtime admission, or release approval.

**Source basis:** PDP-1 owner-defined `media.operation.job-list.v1` already defines the exact bounded query request (`limit`, 1..1000) and result (`jobs`, `observedAt`, `readVersion`), scoped to host-attested tenant and principal, preserving raw job status without claiming provider/attempt finality. PDP-1's separate `media.operation.capability.media-job-list` contract has a different broader typed-query/page shape; it is not the request/result contract exposed by the installed CLI's `GET /api/v1/jobs?limit` source observation. PDP-3 recorded that wire as `operationRef: null`; the actual response contains `jobs` only and cannot satisfy the owner-defined `observedAt`/`readVersion` result.

**Decision:** Bind `media.cli.command.job-list.v1` and `media.cli.job.list` to PDP-1 owner-defined `media.operation.job-list.v1`. The CLI accepts one closed `--request-json` object matching that request schema, including an explicit `limit`; the command returns only the exact bounded `jobs` projection with the server-provided `observedAt` and `readVersion`. The host-attested tenant and principal remain out of the request body. For this list result, `readVersion` is an opaque store-issued token identifying the coherent snapshot used for this exact bounded query under that host-attested tenant/principal; the same authoritative read supplies `jobs` and `observedAt`. It is not a cursor/page token, timestamp, response digest, or maximum row `job.version`. `observedAt` is server-generated for that same observation. If the store cannot provide the exact snapshot/version, return `UNKNOWN_OBSERVATION` with no partial job rows; an unavailable store returns `UNAVAILABLE`. The observed `/api/v1/jobs?limit` response is a legacy wire observation, not a conforming adapter, and must not be dispatched through this canonical CLI binding while those result fields are absent. Keep the production command `NOT_ADMITTED` before credentials or network access until a current authenticated adapter returns the exact P1 result. Do not infer provider finality, global absence, cursor pagination, or completion of the broader capability-level page/filter contract from this CLI query.

**Negative acceptance criteria:** reject before dispatch when the exact P1 operation/result adapter is unavailable; never synthesize `observedAt` or `readVersion` in the CLI, accept an alternate P2 capability-operation schema, treat caller-supplied tenant/principal as authenticated authority, or reinterpret a bounded page as exhaustive inventory. Never derive `readVersion` from a cursor, timestamp, response digest, or maximum row version; on an incoherent/unversioned store read, return no job rows. Preserve raw status spellings and only the P1 job-summary fields.

**Limits:** The binding is source-defined and the current CLI remains fail-closed. The existing v1 wire adapter, authenticated host identity proof, production qualification, source-free admitted success/UNKNOWN/restart behavior, the broader capability's pagination/filter semantics, and independent PDP review remain open. No PDP phase or runtime admission status is upgraded by this decision.

### PXD-243 — Define the offline reconnect replay-result projection

**Authority:** Delegated Media technical product-owner decision under the user's explicit 2026-11-26 direction to make product and integration choices and continue implementation. This defines the Media client result projection only; it is not Shared identity or project-owner acceptance, independent PDP review, runtime admission, or device-security qualification.

**Source basis:** PDP-1 `offline-sync.yaml#ownerDefinedOfflineSemantics/idempotencyGuard` requires exact trusted-scope and canonical-operation identity, a server-computed canonical payload digest, same-receipt/no-second-effect behavior for a matching identity and digest, conflict for a different digest, and UNKNOWN with reconciliation before retry. `libs/audio-video-client/src/offline-reconnect.ts` already validates the host result's tenant, project, edit, idempotency key, and expected version, but its APPLIED projection does not carry the host's replay disposition. The current J-23 host route and canonical project-edit operation remain unbound.

**Decision:** For `OfflineReconnectOperations.applyEdit`, an `APPLIED` result requires a nonempty durable owner receipt. `replayed: false` means the current exact request identity and server-computed canonical payload digest created the committed effect and receipt. `replayed: true` means the owner found that same identity and digest already committed and returned its original receipt without creating a second effect. When present, the client snapshots the boolean once and preserves it only on the immediate successful reconnect result. A missing flag leaves the receipt-backed `APPLIED` outcome intact and omits replay metadata; the client does not infer either boolean. A present non-boolean flag, malformed receipt, or mismatched identity maps to `OUTCOME_UNKNOWN` without issuing a new request or blind replay. A `CONFLICT` or `OUTCOME_UNKNOWN` result carries neither receipt nor replay flag. The encrypted local queue persists its APPLIED state and receipt; it does not persist the per-response replay flag.

**Negative acceptance criteria:** Do not infer replay from a request key, matching payload, receipt presence, transport status, local queue state, or local rearm/retry history. The UI may label an outcome `REPLAYED` only when the coordinator returns owner-supplied `replayed: true`; `false` or absent metadata stays `APPLIED` when the exact receipt is valid. Never accept `replayed` without the exact owner receipt and matching echoed scope/edit/request/version identity. Conflict and UNKNOWN carry no success receipt or replay claim. `replayed` proves neither current rights nor new authorization, provider finality beyond the exact receipt, or a second effect. A timeout, malformed receipt or flag, stale identity, or ambiguous owner result remains UNKNOWN under the same identity.

**Limits:** This source decision and SDK mapping do not define or admit a J-23 HTTP route, authenticated host identity, current rights authority, canonical project writer, or durable owner readback. J-23 remains NOT_ADMITTED pending its exact operation/channel contract, source authority, scenario acceptance, and qualified device-security review. No PDP phase, independent acceptance, or release status is upgraded.

### PXD-244 — Seed a bounded J-15 simulation development case

**Authority:** Delegated Media technical product-owner decision under the user's explicit 2026-11-26 instruction to decide and continue. This selects one local development acceptance input only; it is not independent PDP acceptance, a qualified scientific conclusion, measurement evidence, or runtime/release admission.

**Source basis:** PDP-0 `media.simulation.scientific-demo` requires a local simulation candidate to be distinguished from validated results and scientific conclusions. The existing DEV_ONLY `/dev/v1/simulations` contract and `MediaDevSimulationIT` already provide a typed undamped `DAMPED_SPRING` input, a durable PostgreSQL/S3 result path, a `DETERMINISTIC_MODEL_OUTPUT_NOT_MEASUREMENT_EVIDENCE` label, and a closed-form spring oracle.

**Decision:** Use the existing J-15 positive test case as the owner-seeded development scenario: mass `0.5 kg`, spring constant `200 N/m`, damping `0 kg/s`, initial position `0.1 m`, initial velocity `0.3 m/s`, and duration `2 s`. The independent analytic reference is the undamped oscillator equation with `ω = sqrt(k/m)`, `x(t) = x0 cos(ωt) + (v0/ω) sin(ωt)`, `v(t) = -x0ω sin(ωt) + v0 cos(ωt)`, and conserved energy `E = 0.5 m v² + 0.5 k x² = 1.0225 J`. Compare the final values from the exact stored result against this reference under the declared solver tolerances; preserve the result digest and scenario/request identity across restart. The existing `0.2 m` maximum-amplitude constraint is the positive pass bound; the paired `0.01 m` bound remains a negative case that must abstain with `CONSTRAINT_VIOLATED` and expose no trace or plot. Keep the `productionEligible:false` and simulation-only labels.

**Negative acceptance criteria:** Do not represent the analytic oracle as an empirical measurement, calibrated model, independent scientific qualification, or real-world prediction. Do not alter the physical model, solver, or output to force a pass. A violated constraint, invalid or stale input, solver failure, or ambiguous outcome must remain rejected/abstained/unknown without a successful simulation artifact. This seed does not bind a user-facing J-15 action, authority, channel, or external reference provider.

**Limits:** This decision supplies a reproducible local J-15 input and independent mathematical oracle only. PDP-3 action/state/scenario/channel bindings, authenticated production runtime, external measurement, independent scientific review, and production eligibility remain open; J-15 remains OPEN.

### PXD-245 — Define a bounded DEV_ONLY J-24 job submission batch

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to make the appropriate decisions and continue. This defines one local-development CLI batch slice only; it is not independent PDP acceptance, qualified provider or rights approval, host qualification, production admission, or release authorization.

**Source basis:** PDP-0 `.product-experience/pdp-0-product-truth/journey-catalog.yaml#journeys/@id=J-24` requires a public command/request schema, explicit plan approval or policy input, per-item client keys and budgets, per-item terminal/partial/unknown outcomes, and restart reconciliation that distinguishes stopping observation from cancellation. PDP-3 `.product-experience/pdp-3-product-experience/cli/local-development-command-registry.yaml#commands/@id=media.cli.local-development.job.submit` binds `ghatanamedia-api-dev job submit` to P1 `.product-experience/pdp-1-domain-data/operations.yaml#individualOperationContracts/records/@id=media.operation-slice.submit-job`, requires `--artifact` and `--request-id`, permits `--job-type` and `--await-finality-ms`, and points to PXD-042 for tenant/request-ID and canonical-payload-fingerprint replay semantics. A matching replay returns the same logical job; a changed payload conflicts. P2 `.product-experience/pdp-2-design-interface-system/cli-language.yaml#ownerDefinedMachineOutputRules/@id=media.cli.machine-output-exit-semantics.v1`, `#ownerDefinedMachineOutputRules/@id=media.cli.wait-timeout-semantics.v1`, and `#ownerDefinedMachineOutputRules/@id=media.cli.local-interruption-boundary.v1` require truthful JSON, unknown finality on unresolved observation, and no inferred remote cancellation. These sources do not admit an HTTP batch, a production batch command, or an externally qualified result.

**Decision:** Define the first J-24 batch slice as `ghatanamedia-api-dev batch run --file <path> --confirm-sha256 sha256:<64-lowercase-hex>`, on the existing loopback DEV_ONLY channel only. The confirmation must equal the SHA-256 of the exact file bytes read by the CLI. It confirms the selected plan only; it cannot grant identity, tenant, authority, rights, policy, or provider permission. The closed JSON document has exactly `schemaVersion` and `items`; `schemaVersion` is `media.dev.batch.v1`, and `items` contains 1–16 independent existing-artifact submissions. Each item has exactly `id`, `command`, and `options`; `command` is exactly `job submit`, `id` is a unique opaque string of 1–128 characters, and `options` has exactly `artifact`, `request-id`, `job-type`, and `await-finality-ms`. `artifact` is an existing artifact ID; `request-id` is the stable per-item client key; `job-type` is explicit and canonical; and `await-finality-ms` is an integer in 1–300000. Caller identity, tenant, endpoint, authority, policy decision, and provider selection are not accepted from the file. The plan contains no cross-item references or implicit dependency ordering.

The CLI reads and validates the complete bounded file, validates the exact confirmation hash, checks unique IDs and request IDs, and validates every item before dispatching any item. It then dispatches items sequentially through the existing local-development `job submit` path, preserving the same tenant, principal, artifact, job type, request ID, and other exact payload fields for reconciliation. It stops at the first item that is not a successful terminal result; later items are `NOT_RUN`. A result is `SUCCESS` only when the local DEV_ONLY Media job record is observed as terminal `COMPLETED` for the exact returned job identity within that item's wait budget. Terminal `FAILED` and `CANCELLED` remain typed non-success outcomes. `ACCEPTED`, `RUNNING`, timeout, interruption, missing or mismatched readback, malformed response, and any other ambiguous disposition are `OUTCOME_UNKNOWN`; no success or output artifact is inferred from submission acceptance or a process exit. The batch writes one versioned JSON result to stdout. Its top-level keys are `schemaVersion`, `commandId`, `batchId`, `planFingerprint`, `items`, and `summary`; `batchId` equals the exact plan fingerprint. Every item has `id`, `command`, `requestId`, `status`, `finality`, and `exitCode`, with optional exact `jobId`, returned `result`, typed `error`, and same-request `resume` guidance. Item status is `SUCCESS`, `ERROR`, `OUTCOME_UNKNOWN`, or `NOT_RUN`. `finality` is `COMPLETED`, `FAILED`, `CANCELLED`, `UNKNOWN`, or `null`; a definitive command error with no exact terminal job record has `ERROR` and `null`, while only owner-read terminal records establish job `FAILED` or `CANCELLED`. The summary records total, succeeded, failed, outcome-unknown and not-run counts, terminal-finality counts, the first stopped item, `atomic:false`, and overall success. Exit success requires every item to have exact terminal `COMPLETED` status. A retry after restart must use the same file content, confirmation fingerprint, item request IDs, and unchanged payloads; the existing owner fingerprint behavior returns the same logical job or conflicts on changed payload. The batch never creates new keys, automatically retries an unknown item under a new identity, continues past a non-success item, or sends cancellation on timeout or interruption.

**Negative acceptance criteria:** reject unknown top-level or item fields, duplicate item IDs, duplicate request IDs, unsupported command identities, a bad or missing plan confirmation, out-of-range budgets, missing/invalid job type or artifact reference, non-loopback endpoints, and non-DEV_ONLY identity before any item dispatch. Every item remains subject to the existing local host's tenant/principal checks, command permissions, current policy and artifact authorization; plan confirmation and batch membership are not authority. Never treat `202/ACCEPTED`, `RUNNING`, a timeout, a signal, an accepted cancellation request, or a client process exit as job completion. Never report provider finality, qualified rights, external delivery, or verified output content from a DEV_ONLY job status. SIGINT stops local observation only; any unresolved active item remains `UNKNOWN` under its original request identity. Production submit/cancel and any HTTP batch endpoint remain fail-closed.

**Limits:** This decision authorizes implementation and local verification of the bounded CLI composition only. P2's exact composition definition and P3's local-development command/action/state/scenario/channel registration define this sub-slice; the broader PDP-3 J-24 journey remains a proposal and is not accepted by this decision. The existing point-in-time job-read contract does not certify an external provider effect or output artifact; successful local job completion is DEV_ONLY evidence only. The broader J-24 verified-output journey, CLI/API equivalence, authenticated production host, external rights/provider acceptance, independent PDP review, native PDP closure, release qualification, and production admission remain open. J-24 remains OPEN.

### PXD-246 — Bind the accepted-job Event Plane projection

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This defines Media's projection of its existing canonical `media.job.accepted` event into the published Event Plane request schema; it is not Event Plane owner acceptance, independent PDP review, live credential/stream qualification, subscriber authorization, consumer-effect proof, or production admission.

**Source basis:** PDP-1 `media.event-contract.media-job-accepted` already fixes the event ID, committed timestamp, aggregate, classification, and exact payload `{jobId, operationRef: media.operation-slice.submit-job, admissionState: ACCEPTED}`. PDP-2's existing binding identifies the accepted V016 intent and preserves V011 as a separate compatibility family. The current Event Plane OpenAPI accepts caller event identity, version, timestamp, correlation/causation, source, JSON payload, and string-valued headers; its append receipt and exact lookup expose the fields already required by PDP-1. Event Plane authentication replaces tenant and principal hints with identity from the verified workload credential; `userId` is separate optional stored metadata without authority semantics.

**Decision:** For V016 `media.job.accepted` only, send the exact three-field accepted-job payload directly as Event Plane `payload`. Map aggregate type, aggregate ID, decimal aggregate version, and data classification into the namespaced string headers `media.aggregateType`, `media.aggregateId`, `media.aggregateVersion`, and `media.dataClassification`. Map event version, committed time, correlation ID, and nonblank causation ID to the corresponding top-level request fields; set `source=media` and `contentType=application/json`. Use the existing trusted-tenant-scoped idempotency key and validate the complete 201 receipt. Send `X-Tenant-Id` from the outbox tenant as required transport scope; Event Plane authentication must resolve the same tenant. Do not send the submitting principal as `X-Principal-Id` or `userId`; let Event Plane derive the authenticated principal from the relay workload credential. Do not synthesize `principalRef`. During exact lookup, compare all submitted canonical fields and the Media namespaced headers, require the returned platform principal metadata to be nonblank, and do not compare it to the submitting actor. Preserve the current generic projection for other lifecycle event types until their owner mappings are defined.

**Negative acceptance criteria:** reject an accepted event with any extra/missing payload key, wrong `jobId`, operation, admission state, event ID, aggregate type, or unsupported classification before dispatch; do not put the accepted payload inside an `attributes` wrapper; do not forward the submitter principal in Event Plane authentication or `userId`; do not infer actor authority from the authenticated workload, a transport partition, or optional metadata; do not accept a receipt or readback that mismatches event identity, tenant, stream, idempotency key, payload, timestamp, correlation/causation, aggregate headers, or classification; do not claim consumer acknowledgement or terminal job effect from append receipt.

**Limits:** This decision closes the Media-side request-field mapping for the current Event Plane API and permits focused local implementation/verification. The API owner still controls its wire contract and authenticated deployment. Event Plane credentials, stream admission, V011/V016 safe-drain/cutover, consumer identity/authorization, durable consumer-effect readback, independent review, and production qualification remain open; `media.dev.transactional-event-outbox` and `media.dev.public-events` remain OPEN.

### PXD-247 — Persist source ordinal with canonical stream ACK

**Authority:** Delegated Media technical product-owner decision under the user's explicit direction to decide and continue. This defines Media's internal source-position checkpoint semantics for canonical stream frames. It is not source-provider authentication, consent approval, clock qualification, independent PDP acceptance, or runtime admission.

**Source basis:** PDP-0 `media.stream.frame.submit` defines typed stream-session and consent/capability inputs, and requires exact source lineage only when a source is consumed. PDP-1 defines the canonical `(tenantId, sessionId, sequence)` frame identity and session state, but does not bind an accepted Media sequence to a source position. The existing audio and video source-capture contracts already observe a source version and ordinal cursor, require exact contiguous source and Media sequences, and keep the two sequence spaces distinct. The canonical PostgreSQL store already reserves a frame before provider dispatch and commits the accepted Media sequence under the session lease/version fence. Video source-time contracts explicitly prohibit inferring PTS from transport milliseconds.

**Decision:** This is an internal source-capture/runtime/store binding only; no public REST, gRPC, SDK, or caller-settable request field is added. A canonical stream session may begin without a source checkpoint. The first source-bound frame may establish one only when the session has no prior accepted Media frame. Store the exact source version reference and nonnegative signed-64-bit source-reported ordinal cursor with the corresponding Media sequence ACK in the same fenced transaction. Reserve `Long.MAX_VALUE` as the exhausted cursor sentinel; it is not an acceptable frame cursor. Each subsequent source-bound frame must retain the same source version and advance the source cursor by exactly one while Media sequence advances independently by exactly one. Once established, a non-EOS frame without the next source pair, a changed version, a gap, a regression, or an exhausted cursor must be rejected before provider dispatch. A durable EOS ACK preserves the last accepted source pair. Sessions with prior unbound Media frames cannot be source-resumed. The pair is a checkpoint of source-reported identity only: the cursor has no timing meaning, and neither transport timestamps nor wall time establish source PTS. Resume after process restart still requires the authenticated source to confirm the exact version and next source cursor and the runtime to recheck current consent and lease.

**Negative acceptance criteria:** never add source version/cursor to a public caller-controlled request; never advance source cursor without the matching durable Media ACK; never advance either checkpoint on a rejected/stale frame or failed database transaction; do not accept a noncontiguous source cursor, source-version change, source frame after an unbound accepted Media frame, a non-EOS frame that omits source position after source binding, `Long.MAX_VALUE`, or advancement from the last available ordinal; do not derive cursor from Media sequence, transport timestamp, wall clock, or PTS; do not treat a persisted pair or local fixture as source authentication, current consent, qualified clock, successful resume, or provider admission.

**Limits:** This bounded PDP-1 delta permits local implementation of exact source ordinal persistence and readback. It does not define source-clock mapping, PTS recovery, authenticated transport, external source authority, independent qualification, runtime/production admission, or load qualification. The source-capture, qualified-clock, consent/revocation, and live-adapter obligations remain open in `media.dev.stream-session-authority`.

### PXD-248 — Persist raw video presentation-time observation with source ACK

**Authority:** Delegated Media technical product-owner decision under the user's explicit direction to choose and apply the technical disposition. This defines only Media's internal persistence behavior for an observed source presentation-time value; it is not source authentication, clock qualification, consent or rights approval, independent PDP acceptance, runtime admission, or release approval.

**Source basis:** PXD-247 defines the sourceVersion/sourceCursor checkpoint committed with the canonical Media ACK and explicitly leaves PTS/timebase separate. PDP-1 `media.domain.stream-frame` already identifies source-bound internal frames; `VideoFrameTimebase.SourceTimestamp` already represents exact KNOWN ticks/timebase/clockId and explicit UNKNOWN, while the canonical stream store currently loses that observation after frame acceptance. `transportTimestampMillis` is a distinct legacy transport value without source clock identity.

**Decision:** For internal source-bound VIDEO frames only, retain one exact raw presentation-time observation with the existing sourceVersion/sourceCursor and Media sequence ACK in the same session-store transaction and under the same session lease/version fence. `KNOWN` contains signed 64-bit ticks, positive signed 64-bit rational timebase numerator and denominator, and a bounded opaque ASCII `clockId` (1–128 characters, `[A-Za-z0-9][A-Za-z0-9._:-]*`). `UNKNOWN` contains only a nonblank reason of at most 256 Unicode code points that excludes NUL and unpaired surrogates (so PostgreSQL text columns can preserve it exactly); ticks, rational fields and clockId are null. Preserve each field exactly as observed; perform no conversion, normalization, rescale, clock comparison, or trust decision in persistence. A source-bound VIDEO frame without a valid KNOWN or UNKNOWN value is rejected before provider dispatch. Existing source-bound VIDEO sessions may have no observation when they predate this change; this absence remains explicit rather than being converted into an invented UNKNOWN. AUDIO source progress carries no source PTS and `transportTimestampMillis` is never interpreted as one. Legacy unbound VIDEO frames remain unchanged and carry no source presentation observation. EOS carries no new source position or presentation observation and preserves the last accepted source pair and observation. This checkpoint is internal to capture/runtime/store and is not a public REST, HTTP, gRPC, SDK, caller-controlled request field, or stream-inspection response.

**Negative acceptance criteria:** do not fabricate an UNKNOWN reason or numeric/clock values; do not accept an UNKNOWN value with any ticks, timebase, or clockId; reject zero/negative timebase, overlong/invalid clockId, blank/overlong UNKNOWN reason, NUL/unpaired surrogates in the reason, or missing observation on a source-bound VIDEO frame before provider dispatch; never attach PTS to AUDIO or unbound legacy frames; never derive PTS from transport milliseconds, source ordinal, or Media sequence; never rescale or decide clock trust; never expose the raw observation through public wire or stream-inspection projections; do not treat its persistence as source identity, rights, consent, qualified clock, replay authority, or production admission.

**Limits:** This PDP-1 delta permits local storage and exact restart readback of the raw source-reported value only. It does not qualify the source, its clock, PTS ordering/meaning, consent, rights, or runtime admission. Trusted source identity, current consent/revocation, qualified source clock, measured load and production admission remain open in `media.dev.stream-session-authority`.

### PXD-249 — Map Shared verified identity without inventing an authority reference

**Authority:** Delegated Media technical product-owner decision under the user's explicit direction to resolve the Shared-to-Media identity mapping. This resolves only the identity projection; it is not a Shared security approval, workspace grant, rights or consent decision, independent security review, runtime admission, or release approval.

**Source basis:** Shared `JwtAuthenticationVerifier.VerifiedJwt` verifies the configured HMAC signature, issuer, audience, subject, tenant claim, expiry, and optional `nbf`/`iat`, then returns subject, tenantId, issuer, audience, expiresAt, permissions, and claims. Media `MediaVerifiedIdentityContracts.VerifiedIdentity` and `MediaSourceAuthorizationContracts.AuthenticatedPrincipal` separate authenticated identity and assurance from rights/consent. The Shared gRPC `JwtServerInterceptor.VerifiedIdentity` carries subject, tenantId, and roles only; `TenantGrpcInterceptor` metadata is a comparison input, not identity. Neither Shared identity contract contains `authorityRef`, workspace membership/revision, policy epoch, delegation, or service-account class.

**Decision:** When a Media ingress is explicitly wired to the Shared verifier, construct the request's Media `VerifiedIdentity` from `VerifiedJwt.issuer`, `subject`, and `tenantId`, mark it `SHARED_SECRET_JWT`, and set `authenticatedAt` from the server verification time; its existing `principalId()` projection maps the verified subject, and `toAuthenticatedPrincipal()` carries that tenant/principal/assurance into Media. Use the issuer, audience, and expiry only at that request boundary to verify the configured issuer/audience and current token lifetime; do not persist them as a reusable grant or claim that `AuthenticatedPrincipal` alone proves continuing authority. Signed permissions or roles may feed the exact method-level RBAC check only; they do not establish workspace membership, resource access, consent, source rights, delegation, approval, or provider admission. `authorityRef` has no Shared source field and is not derivable from issuer, audience, subject, tenant, or permissions; Media must obtain any required authority reference from its own current policy/evidence resolver. Caller identity hints remain compare-only. Do not use the Shared gRPC context record, which omits issuer/audience/expiry, as a substitute for the richer verified token or as continuing session authority.

**Negative acceptance criteria:** never create or infer `authorityRef`, workspace membership/revision, delegation, policy epoch, service-account class, consent, source rights, or reviewer approval from a Shared identity token or role; never use caller-supplied tenant/principal/workspace fields to widen scope; never treat method permission as object authorization; never reuse an expired token identity for a later request or session effect; never represent this mapping as proof of an externally deployed issuer, workspace resolver, current policy, or production admission.

**Limits:** This source-backed PDP-1 mapping may be implemented only at an ingress that receives the actual Shared verifier result. The current Media Agent Tool path remains `MULTIMODAL_NOT_ADMITTED` until current workspace/delegation/resource resolution and canonical job submit/result readback exist. Deployed identity configuration, rights/consent authorities, independent security review, and production admission remain unverified.

### PXD-251 — Define host-observed camera and microphone indicators

**Authority:** Delegated Media technical product-owner decision under the user's explicit direction to determine and apply the camera/microphone indicator semantics. This resolves only the read-only PDP-2 presentation mapping; it is not permission to open a device, browser permission, consent, source rights, authorization, independent review, runtime admission, physical-device qualification, or release approval.

**Source basis:** PDP-0 `requirements.yaml#recorderStudioProfile/acceptanceClauses/@id=MEDIA-REC-P0-AC-009` requires exact device/media identity, allowed signals, timebase, rights, and sync policy for requested microphone, camera, or prerecorded sources; `.../@id=MEDIA-REC-P0-AC-011` requires truthful unavailability and authorized recovery when a source disappears, fails admission, or loses permission. PDP-1 `recorder-studio-contracts.yaml#canonicalOperationProposals/@id=media.recorder.operation.capture.probe.v1` and `.../@id=media.recorder.operation.capture.start.v1` keep probing observational and capture subject to its admitted operation contract; `capture.start` remains `NOT_ADMITTED`. The existing PDP-2 `recorder-studio-interface.yaml#pdp0AcceptanceCaseProjection/groups/@id=media.recorder.p2.group.sources.v1` provides provider inspection and a declared signal matrix but did not specify camera/microphone activity indicators. In the current host source, `camera-capture-adapter.ts#CameraHostPermissionDisposition` distinguishes `GRANTED`, `DENIED`, `REVOKED`, and `UNKNOWN`; `browser-camera-host.ts` maps browser `prompt` permission to `UNKNOWN`. `MediaStreamTrack.kind` and `readyState` provide the host-observed track modality and live/ended state.

**Decision:** Render camera and microphone as separate, read-only status indicators derived only from the host-observed selected track of the matching kind (`video` for camera, `audio` for microphone) and its permission state. A matching `live` track with `GRANTED` permission is `ON`. With `GRANTED` permission and no selected live track, show `OFF`; an ended track or host-observed closed stream is `OFF / ENDED`. `PROMPT` or `UNKNOWN` permission is `UNKNOWN / AWAITING PERMISSION`. `DENIED` or `REVOKED` permission is `BLOCKED`. An unknown track readback or a track whose kind does not match the indicator remains `UNKNOWN`; it must never be presented as `ON`. Permission denial/revocation takes precedence, then prompt/unknown permission, then ended/closed state; `ON` is possible only for the matching live track plus `GRANTED` permission.

The indicator communicates observed device activity and browser permission state only. It is not evidence of permission, consent, source rights, authorization, or a qualified recording. It exposes no device ID or device label. Rendering it performs no capture, prompts no browser permission dialog, and never reopens a device. Existing source-selection and capture action contracts remain the only path for opening a device; this decision adds no new action and does not change their admission or gesture requirements.

**Negative acceptance criteria:** never infer `ON` from user intent, permission alone, a selected source name, prior indicator state, or an unobserved track; never map `PROMPT`/`UNKNOWN` to `OFF` or trigger a prompt to resolve them; never present a mismatched audio/video track as the requested device; never continue to show `ON` for ended/closed tracks; never expose device identifiers or sensitive labels; never present the indicator as consent, rights, authorization, or capture qualification; never open, stop, or reopen a device from indicator rendering.

**Limits:** This closes the PDP-2 indicator presentation rule and supplies a pure local projection only. It does not implement capture host readback, canonical session/source-clock binding, source rights or consent resolution, physical browser/device testing, PDP acceptance/closure, runtime admission, or release. The `media.dev.camera-source-capture` task remains `OPEN` for those obligations.

### PXD-252 — Seed one source-free J-14 analytic dynamics example

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This selects one exact, source-free development example for J-14; it is not independent domain review, solver qualification, scientific measurement, physical-world validation, or runtime/release admission.

**Source basis:** P0 J-14 requires an identified domain/model, equations, unit-bearing conditions, validity range, solver envelope, and fidelity tier. P1 already declares `media.declarative.oracle.force-motion.v1` as an analytical reference with constant net force, constant mass, one dimension, zero initial position/velocity, no friction, and expected `a=3 m/s²`, `v=6 m/s`, `x=6 m`. P3 already declares `media.declarative.p3.scenario.newton-constant-force.v1` with the same input and expected values. `MediaDevSimulationIT.realLauncherSolvesAgainstAnalyticTruthAbstainsWhenUntrustworthyAndSurvivesTheFaultSuite` executes this vector through the DEV_ONLY launcher and compares the exact stored S3 result bytes with the analytic outputs.

**Decision:** For the single Media-owned source-free J-14 development seed, use a 1D constant-net-force model with mass `2000 g` (`2 kg`), force `6000 mN` (`6 N`), zero initial position and velocity, and duration `2000 ms` (`2 s`). The closed-form reference is `a=F/m`, `v(t)=v0+(F/m)t`, and `x(t)=x0+v0t+(F/(2m))t²`, yielding `3 m/s²`, `6 m/s`, and `6 m`. Use only the existing test solver envelope: adaptive mode, `maxStep=0.5 s`, `minStep=0.0001 s`, position/velocity tolerances `1e-9` in their respective SI units, at most 1,000 accepted steps and 100,000 iterations. The existing test reads the result from S3, verifies its content hash, checks acceleration exactly and velocity/displacement within `1e-12`, and preserves request/tenant/principal identity in the durable store. P0, P1, and P3 may link this exact seed; the existing P1 oracle remains `ANALYTICAL_ORACLE_DECLARED_ONLY_NO_SOLVER_QUALIFICATION`, and the P3 scenario remains `ANALYTICAL_REFERENCE_ONLY`.

**Negative acceptance criteria:** Do not infer a general domain model, friction, multi-dimensional dynamics, initial conditions, validity outside the declared 0–2 s interval, or other solver bounds from this example. Do not treat the analytic result as an empirical measurement, calibrated model, independent scientific qualification, or real-world prediction. Do not change the existing P1/P3 qualification, proposal, runtime, channel, or admission states. Every other J-14 domain case continues to require its actual owning domain's model/reference and approval; TutorPutor-owned model or pedagogy remains TutorPutor authority.

**Limits:** This decision links one existing analytic oracle and one existing durable DEV_ONLY test vector; it makes no implementation change and reuses compatible test evidence. Authenticated production execution, external domain model references, independent scientific review, complete J-14 action/state/channel acceptance, and production qualification remain open. `media.dev.outcome-scientific-simulation` stays OPEN.

### PXD-250 — Bind audio noise suppression to a caller-designated noise span

**Authority:** Delegated Media technical product-owner decision under the user's explicit direction to decide and continue. This selects one bounded local DSP behavior for `media.enhance.audio.noise-suppression`; it is not license or source-rights approval, independent quality review, production admission, or release approval.

**Source basis:** PDP-0 `media.enhance.audio.noise-suppression` already requires exact consumed-source lineage, source preservation, explicit measurement distinctions, and a local candidate, while leaving method/profile selection unresolved. PDP-1 operation `media.operation.capability.media-enhance-audio-noise-suppression` accepts a source artifact/version and policy but currently has an empty parameter object. `speech-audio-rust` already implements bounded caller-designated `NoiseProfile::estimate`, deterministic `denoise` with `DenoiseOptions::DEFAULT`, and immutable `AudioComparison` snapshots with comparison diagnostics and exact source restoration. Its local DSP documentation does not claim a learned model or perceptual qualification.

**Decision:** Select the existing deterministic `speech-audio-rust` block RMS gate as the fixed versioned profile `RMS_BLOCK_GATE_V1`, with the existing `DenoiseOptions::DEFAULT` values: `thresholdMultiple=2.0`, `floorGain=0.08`, and `blockFrames=256`. The request must carry a caller-designated `noiseOnlyFrameRange` as a half-open `[startFrame,endFrame)` span measured in decoded PCM frames of that exact `input1` artifact/version. The range is evidence supplied by the caller, not a classification: Media must not infer it, detect noise, or label content as noise. The range must be non-empty, within the decoded source frame count, and no more than 2,000,000 frames. Reject malformed, out-of-bounds, or over-limit ranges before producing a candidate. The caller may select only the fixed profile reference, not alter its values or supply alternate gate options.

On success, return a distinct local candidate and the existing comparison diagnostics while retaining the immutable source snapshot for exact undo. A reference is optional; without a separately supplied independent reference, reference-based SNR values remain absent. RMS, changed-sample count, clipping counts, and stereo correlation delta are diagnostics only and do not establish perceived improvement or quality. Preserve existing license, provider, implementation, and runtime-admission states.

**Negative acceptance criteria:** never infer or classify the noise-only span; never accept an empty, reversed, source-out-of-bounds, or greater-than-2,000,000-frame span; never interpret frame indices as interleaved sample indices; never bind a span to a different source artifact/version than `input1`; never permit caller overrides for threshold, floor gain, block length, or method; never overwrite/mutate the source or expose a candidate after validation/processing failure; never manufacture reference metrics when no independent reference was consumed; never present waveform diagnostics as perceptual, speech-intelligibility, or reference quality proof; do not add a model/provider, change license or rights status, or admit production execution.

**Limits:** This bounded P0/P1 definition permits local implementation and focused synthetic verification of the fixed gate, validation, source preservation, diagnostics, and undo. It does not establish lawful real-source/reference evidence, host A/B quality, perceptual qualification, independent review, licensing, deployment, runtime admission, or release readiness. Keep `media.dev.audio-repair-and-comparison` open for those obligations.

### PXD-253 — Bind one J-13 local coordinate profile example

Under the user's delegated Media technical product-owner authority, select only the existing source-free local GLB fixture profile for `media.dev.outcome-three-dimensional-animation`: `urn:media:frame:glb@v1`, right-handed, +X/+Y/+Z, metre positions, XYZW unit quaternions, and GLB 2.0 binary output. The local candidate encodes time as FLOAT32 seconds and reports FLOAT32 approximation loss. Its fixture lineage is the test-authored source version `tenant-j13/rig-source/rig-source:v3` and project revision `project:j13:revision-7`; its SHA-256 binds the exact local bytes for integrity only.

The existing PDP-1 `spatialTransformDeclarationContract` requires exact frame fields and caller-supplied frame versions while leaving coordinate conversion algorithms unselected. The selection is grounded in `modules/production/spatial/src/main/java/com/ghatana/media/production/spatial/SpatialRigEngine.java`, `modules/production/spatial/src/test/java/com/ghatana/media/production/spatial/AnimationJ13LocalScenarioSliceTest.java`, and `integration-tests/src/test/java/com/ghatana/media/integration/MediaDevRigRenderIT.java`; the latter independently exercises the dev rig path and checks matching GLB coordinate metadata. The `ELIGIBLE` rights callback in the local test is a synthetic fixture, not current rights authority. This binds one DEV_ONLY profile example and adds no transform algorithm, default, conversion, runtime route, or general coordinate qualification.

For the canonical spatial-export request shape only, bind the required source/target references to this same fixture profile: coordinate-system refs `urn:media:frame:glb@v1`; axis-convention refs `media.dev.j13.axis-convention.glb-rh-posx-posy-posz:v1`; unit-registry refs `media.dev.j13.unit-registry.glb-metre-xyzw:v1`; and loss-policy ref `media.dev.j13.loss-policy.glb-float32-approximation:v1`. These are DEV_ONLY opaque decision identities, not claims that general coordinate, axis, unit, or loss registries exist. Source and target refs are equal only because this fixture already matches the selected frame; this asserts no conversion. The unit identity binds the selected metre position and XYZW unit-quaternion representation. The loss identity permits only the local GLB candidate's reported `FLOAT32_APPROXIMATION` for the source-defined fields `animation.inputTimeSeconds`, `animation.outputTranslation`, and `animation.outputRotation`, with `FLOAT32_SECONDS` time encoding. The fields are grounded in the exact J13 frame/profile above and `SpatialRigEngine.java`; P1 execution admission and qualification remain unchanged.

Negative criteria: do not apply this frame, profile, or opaque refs to any other source, rig, scene, or coordinate convention; missing or unsupported refs must remain NOT_ADMITTED before render/output effects; reject or isolate unsupported profile combinations instead of silently converting or retargeting; do not create or imply general-purpose registry entries or a conversion algorithm; do not infer real-world alignment or accuracy; do not treat a local SHA-256, synthetic source/project references, dev integration, or GLB bytes as durable project/job lineage, an authoritative artifact/acceptance receipt, supported-viewer parity, current rights, or production admission. Keep J-13 open pending supported-viewer parity, durable lineage and authoritative receipt, current source-rights/runtime authority, qualified independent coordinate review, and full journey acceptance.

### PXD-254 — Bind one J-12 local animation example

Under the user's delegated Media technical product-owner authority, select the existing source-free `MediaDevAnimationIT` scene as one DEV_ONLY example for `media.dev.outcome-two-dimensional-animation`. The selected fixture is 320×180, 48 frames at 24/1 fps, background `#101828`, three deterministic vector shapes with the test-authored easing curves, and one 16×16 checkerboard PNG generated in the test from `#FFFFD000` and `#FF2060FF`. Its PNG version is the SHA-256 of the exact generated bytes. The local launcher renders H.264/yuv420p at CRF 14, stores the MP4 and manifest through PostgreSQL/S3 Testcontainers, and the test reads the stored bytes back for exact digests, decoder/PTS and golden-curve assertions. Reuse the unchanged `MediaDevExplorerAnimationLiveIT` record for the existing Chromium decode check. These tests bind a reproducible synthetic source/result example; their random tenant/principal/asset/request IDs and TEST rights attestation do not confer current source authority or real rights.

Negative criteria: do not interpret the synthetic attestation as legal or owner approval; do not reuse the test fixture for a real or externally supplied source; do not infer canonical project/job authority, a production receipt, output lineage beyond the testcontainers run, external delivery, or production renderer qualification from local persistence and decoder checks. Keep J-12 open pending owner-bound source and scene semantics, current rights and runtime authority, canonical project/job commit/readback and durable recovery, production renderer/export qualification, external delivery where applicable, and full journey acceptance.

### PXD-255 — Bind one J-15 validated simulation seed

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This selects only a secondary source-free validator example for `media.dev.outcome-validated-simulation-pass`, separate from PXD-244's primary hosted spring example; it is not solver qualification, empirical measurement, independent scientific review, external domain approval, durable output acceptance, runtime admission, or release approval.

**Source basis:** P1 already declares `media.declarative.oracle.force-motion.v1` under PXD-252 for a 1D constant-net-force, constant-mass case with zero initial position/velocity, a 2-second horizon, and analytic results `a=3 m/s²`, `v=6 m/s`, `x=6 m`. `ValidatedSimulationPassIntegrationTest` independently constructs the same test-local case and asks `SimulationSemanticValidator` to validate three terminal invariants. The validator-only test uses synthetic input identities and versions with repeated-character digest-shaped placeholders; its verifier callback returns CURRENT synthetically. No referenced owner source is resolved, and this unit test does not persist any result. This constant-force sample is distinct from PXD-244's hosted undamped-spring case and spring-energy reference.

**Decision:** Bind this exact DEV_ONLY seed as J-15's validator-only secondary subrecord without changing the P1 oracle: 2 kg mass, 6 N constant force, zero initial position/velocity, duration 2 s; solver policy `maxStep=0.25 s`, `minStep=0.00001 s`, absolute position tolerance `0.00000001 m`, absolute velocity tolerance `0.00000001 m/s`, at most 100 accepted steps and 1,000 iterations. Test-local terminal invariants are position 6 m ±0.00000001 m, velocity 6 m/s ±0.00000001 m/s, and total energy 0 J ±0.00000001 J. The test-local total energy is kinetic energy plus the constant-force potential `-F·x`; at `x=6 m` and `v=6 m/s`, this convention gives 0 J. It is separate from PXD-244's spring-energy formula and expected `1.0225 J`. The test labels every result `DETERMINISTIC_MODEL_OUTPUT_NOT_MEASUREMENT_EVIDENCE`; it returns an in-memory VALID, REJECTED, or ABSTAIN disposition only. A +1 m terminal-position mutation and a +1 J terminal-energy mutation are rejected as `SEMANTIC_INVARIANT_FAILED`; stale/unknown input references and a mismatched run horizon abstain. These are test-local semantic checks, not general solver tolerances or a persistence policy.

**Negative acceptance criteria:** Do not treat the repeated-character digest placeholders or synthetic CURRENT callback as real source integrity/currentness; do not label any solver result as measurement, physical-world truth, or independent scientific qualification; do not generalize this one-dimensional constant-force model, energy convention, horizon, or solver policy to other domains; do not apply its `0 J` result or energy convention to PXD-244's spring case. Do not claim that PXD-255's validator-only candidate is persisted: `ValidatedSimulationPassIntegrationTest` and `SimulationSemanticValidator` exercise in-memory validation only. PXD-244 separately binds the DEV_ONLY hosted spring output, including its `1.0225 J` analytic spring energy and restart readback. Preserve the P1 force-motion oracle state `ANALYTICAL_ORACLE_DECLARED_ONLY_NO_SOLVER_QUALIFICATION`; keep J-15 open for owner-resolved inputs/currentness, full PDP-3 action/state/channel acceptance, independent scientific qualification where required, production admission, and full journey acceptance.

### PXD-256 — Bind one DEV_ONLY J-20 durable job-recovery example

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This binds only the existing synthetic J-20 recovery tests; it does not approve a production provider, identity, rights grant, source clock, independent qualification, external receipt, or release.

**Source basis:** J-20 requires stable request/job/attempt identity, truthful pending/running/UNKNOWN/terminal observation, recovery without blind resubmission, and durable output readback. The existing `MediaDevJobRestartRecoveryIT` contains three end-to-end methods over the real launcher process, PostgreSQL 16 and LocalStack S3 Testcontainers, a local FFmpeg provider, and a Chromium Explorer watcher. Its `sineWav(seed)` input is a test-generated one-second mono 16 kHz PCM16 WAV with deterministic bytes and an exact SHA-256; per-run tenants, principals, tokens, artifact/job IDs, and fixture clock metadata are synthetic.

**Decision:** Bind this exact suite as a DEV_ONLY source-bound J-20 example. The first method submits five exact `TRANSCODE` jobs and kills/restarts the launcher at before-effect, after FFmpeg output but before commit, and after output commit but before the job row records success. The first two reconcile to `FAILED/RESTART_NO_EFFECT_PROVEN` with no output or receipt; the third reconciles to `COMPLETED` from the unchanged receipt and output digest without rerun. The test also verifies cancellation before commit yields `CANCELLED` without output; cancellation after commit remains `REQUESTED_UNCONFIRMED` while provider success completes the job; same-request replay retains the one job/attempt; unauthorized tenant/principal reads reveal no job detail; and the Chromium watcher observes RUNNING → host unavailable → reachable → COMPLETED without mutation. The installed CLI method drops the submit acknowledgment, reports `OUTCOME_UNKNOWN`, then after restart replays the exact requestId to the same completed job, with one effect and unchanged output bytes. The provider-absent method preserves `OUTCOME_UNKNOWN` after restart and after provider restoration, with no redispatch. Reuse the current recorded 3/3 selector evidence; these test sources and runtime inputs were not changed.

**Negative criteria and limits:** The TEST identity, local development token, fixture clock labels, synthetic policy callback, LocalStack, and local FFmpeg provider do not establish production authentication, real rights/consent, trusted source-clock semantics, external provider finality, production output qualification, or deployment. A receipt is accepted only inside this test's declared local provider/recovery contract. Missing provider evidence must remain UNKNOWN; no retry may create a second effect or replace an UNKNOWN outcome. This decision does not alter any HTTP/CLI/web route admission or canonical runtime authority. Keep `media.dev.outcome-durable-job-recovery` OPEN for current owner authorization, admitted production channel/runtime, external provider proof where applicable, independent review, and full journey acceptance.


### PXD-257 — Bind one DEV_ONLY J-02 resumable upload example

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This selects one reproducible synthetic upload example and records existing evidence; it does not approve production storage, real source rights or consent, host identity, or release.

**Source basis:** J-02 requires immutable source-byte identity, resumable acknowledged-prefix handling, corruption and foreign-scope denial, and artifact integrity inspection. P1 already defines the bounded begin, append-chunk, and complete-upload contracts and PXD-046 recovery rules: chunk ACK reports progress only, callers inspect the same session after uncertainty, a repeated prior index is acknowledged only for an exact persisted chunk receipt, and artifact completion does not establish rights or availability. Existing `MediaDevResumableIntakeIT` and `MediaDevExplorerResumableUploadLiveIT` exercise a generated MP4 through PostgreSQL 16 and LocalStack S3; `MediaLauncherArtifactIntakeRestartIT.authenticatedUploadResumesAcknowledgedPrefixAfterLauncherProcessRestart` covers a smaller direct authenticated HTTP restart case.

**Decision:** Bind the existing primary DEV_ONLY example: FFmpeg generates an 8-second, 640×360, 25 fps H.264/yuv420p MP4 with 440 Hz, 44.1 kHz AAC audio and video noise. The test requires 2–12 MB of exact source bytes and uses 512 KiB chunks. It acknowledges chunk indexes 0–2, SIGKILLs the launcher, then requires the restarted host to report the same upload identity, OPEN status, `nextChunkIndex=3`, and `bytesReceived=1,572,864`; it uploads only indexes 3 onward. The resumed-session fault cases reject corrupt/mismatched digest, malformed digest, gap, negative index, conflicting overlap, oversized data, incomplete completion, and foreign tenant/principal access without advancing the acknowledged prefix. Exact prior-chunk receipt replay returns the original progress; it is not permission for automatic retry. Completion and duplicate completion return the same artifact identity; test assertions compare exact SHA-256, size, PostgreSQL artifact row, S3 bytes, and independently probed H.264/AAC metadata. The browser test separately kills the host during an 8-second upload, restarts it after an outage, and reads back two exact file versions from PostgreSQL/S3. The focused direct-HTTP restart selector uses a distinct synthetic 16 kHz PCM16 WAV split into 128-byte, 128-byte, and remaining-byte segments; it is supporting restart evidence, not the MP4 chunk profile.

**Negative criteria and limits:** Per-run HMAC tokens, tenants, principals, source bytes, `fixture-clock` metadata, and media-rights test attestations are synthetic. `CONFIDENTIAL`, `P30D`, a successful upload receipt, exact digest, ffprobe metadata, and LocalStack/PostgreSQL persistence do not prove real source authority, consent, retention approval, source-clock trust, production storage durability/admission, or downstream processing permission. Keep J-02 open for current owner rights/consent, production storage and host qualification, and complete journey acceptance; preserve P1's NOT_ADMITTED and source-ownership boundaries.

### PXD-258 — Bind canonical stream clock-domain identity to raw VIDEO PTS

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This defines Media's internal session-to-observation consistency rule only; it is not source authentication, clock qualification, rights or consent approval, independent acceptance, runtime admission, or release approval.

**Source basis:** P1 `media.typed-input.stream-session-request` already requires exact `sourceRef`, `sequenceStart`, and `clockDomainRef`; reconnect reuses the exact session and current lease/fence. PXD-248 persists the raw VIDEO presentation-time observation with the source checkpoint and Media ACK, and gives KNOWN `clockId` the bounded opaque ASCII form `[A-Za-z0-9][A-Za-z0-9._:-]{0,127}`. The canonical `StreamSession` persists the PXD-248 observation but currently has no session-level clock-domain field, so it cannot enforce the request's declared domain.

**Decision:** For the canonical Media stream-session contract, `clockDomainRef` is an immutable session binding whose value uses the same exact 1–128 character opaque identifier grammar as PXD-248 `clockId`. Persist it on the session and preserve it exactly across reconnect and restart; a resume cannot replace it. For each source-bound VIDEO frame with a KNOWN presentation-time observation, require exact string equality between the observed `clockId` and the session's `clockDomainRef` before provider dispatch. A mismatch is rejected without reserving a frame, invoking a provider, advancing source cursor, or changing ACK. Preserve an explicit UNKNOWN presentation-time observation and its reason unchanged; it supplies no clock ID and therefore does not establish a match or clock trust. Do not attach source PTS to AUDIO or reinterpret transport milliseconds. Existing sessions and legacy unbound streams with no clock-domain binding remain explicitly unbound and are never assigned a value during migration or recovery.

This equality check is an identity-consistency guard only. It does not prove the source owns or is authorized to report that clock ID, qualify its timebase or timestamp accuracy, resolve `clockDomainRef` through an external authority, authorize the stream, or establish safe reconnect/production behavior. The existing source-version/cursor pair, Media sequence, lease/version fencing, consent checks, and ACK transaction remain independent and unchanged.

**Negative acceptance criteria:** never derive `clockDomainRef` or source PTS from Media sequence, source cursor, transport time, wall clock, caller role, or a prior session; never change the binding on reconnect; never accept a KNOWN VIDEO PTS with a different clock ID; never replace UNKNOWN with fabricated clock fields or turn exact equality into clock qualification; never treat this field as source identity, rights, consent, authority, or production admission; never add it or raw PTS to the existing public REST/HTTP/gRPC/SDK surface; never backfill old sessions with an inferred clock.

**Limits:** This decision enables local persistence and mismatch rejection for the declared session/VIDEO-PTS pair. Trusted source identity, authoritative source-clock mapping evidence, frame receipts, current rights/consent and durable revoke-at-commit fencing, independent acceptance, real transport/load qualification, and production admission remain open. `media.dev.stream-session-authority` and J-29 stay OPEN.

### PXD-259 — Require exact current review before DEV delivery dispatch

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This applies the existing J-22 source precondition to the DEV_ONLY delivery host; it is not a human approval, external destination receipt, independent review, production admission, or release authorization.

**Source basis:** PDP-3 J-22 `.product-experience/pdp-3-product-experience/journey-contracts/deliver-export-with-destination-acknowledgement.yaml` requires the exact output, destination, rights, approval, and external-effect authority to be current before delivery. Its first step explicitly says an exact-target inspection receipt does not prove current approval. P1 `media.operation.action.deliver-exact-version` requires a current authority decision and explicit target-matching confirmation, while P1 J-22 binds delivery request acceptance separately from the typed destination acknowledgment. The current DEV host's `MEDIA_DEV_REVIEW_REQUIRED_FOR_DELIVERY` opt-in allowed destination dispatch with no exact-version review gate when unset; that implementation default did not satisfy the J-22 precondition.

**Decision:** Every new DEV delivery dispatch and every unresolved delivery resume must pass the existing `MediaDevReviewRuntime.deliveryAdmission` check for the exact artifact version before an operation is inserted or bytes are written. The latest decision must be an assigned-reviewer `ACCEPT` in `APPROVAL` scope and remain current for the exact version and lineage head. If the review runtime is absent, return a typed review-authority-unavailable refusal before delivery effects; do not prevent unrelated host routes from starting. Replaying an already destination-confirmed operation remains read-only and does not repeat dispatch admission. Remove the opt-out behavior for delivery; retain the explicit review authority's typed denial, stale, superseded, and unavailable outcomes.

**Negative criteria:** no delivery operation or destination write when review is missing, stale, superseded, outside `APPROVAL` scope, or unavailable; never use request-body identity or a review of another artifact version; never treat a DEV_ONLY synthetic ACCEPT as human approval or qualified evidence; never equate local destination readback with the external destination acknowledgment; never bypass the review check by leaving the old environment flag unset or false.

**Limits:** This closes only the local DEV host's missing-review fail-closed behavior and permits its focused verification. It does not change the public delivery contract or authorize a real external destination. Current owner-issued external ACK evidence, recipient readback, qualified destination authority, independent acceptance, runtime/production admission, and full J-22 acceptance remain open. `media.dev.delivery-export-destination-ack` and J-22 stay OPEN.

### PXD-260 — Bind canonical stream source identity and initial sequence

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This decision specifies the local canonical session binding for P1 `media.operation.capability.media-stream-session-open`; it does not admit the operation or establish external source authority, clock qualification, rights, consent, independent acceptance, runtime admission, or release approval. It supplements PXD-258's immutable `clockDomainRef` rule.

**Source basis:** P1 already requires `sourceRef`, `sequenceStart`, and `clockDomainRef` for `CREATE_NEW` and retains `streamSessionId` for `RESUME_EXISTING`. Media's runtime currently persists source artifact version/cursor, raw VIDEO PTS and clock-domain identity, but has no session-level `sourceRef` or explicit initial Media sequence. The legacy `/api/v1/streams` contract intentionally omits these canonical fields and remains unchanged.

**Decision:** Preserve `sourceRef` exactly as an opaque, versioned session binding; do not normalize it or equate it with a source artifact version, caller identity, source cursor, or clock ID. `sequenceStart` is the first Media frame sequence accepted for a newly created canonical session; it is independent of the source cursor and acknowledgement revision. Initialize `lastSequence` to `sequenceStart - 1`, so the existing consecutive-frame and ACK logic admits the requested first sequence without a special ordering path. Persist both values durably and preserve them unchanged through frame updates, reconnect, and restart. Existing legacy sessions remain unbound (`sourceRef` absent) and retain their historical zero-based start; never infer or backfill a source reference. Legacy `/api/v1/streams` opens continue with no source binding and sequence start zero.

`RESUME_EXISTING` remains NOT_ADMITTED until a canonical reconnect credential and exact resume-result/idempotency binding are present in the owner contract and host context. Do not synthesize that credential from tenant/principal identity, do not reset a durable sequence or ACK, and do not route it through the legacy public endpoint. A supplied source reference is an identity binding only; each source frame, rights/consent check, source-clock observation and lease fence retains its own existing validation and must fail closed when authoritative evidence is unavailable.

**Negative criteria:** never derive `sourceRef` from an artifact digest/version, transport token, caller header, or source cursor; never interpret `sequenceStart` as a source cursor or ACK; never rebind either field on resume; never upgrade an unbound legacy session; never treat either value as source ownership, rights, consent, clock trust, provider admission or production eligibility; never add these fields to the existing `/api/v1` REST/SDK contract or declare the canonical HTTP adapter admitted.

**Limits:** This enables a durable local `CREATE_NEW` binding and exact initial frame sequence for the existing P1 shape. A canonical host caller, source/rights/consent authority, reconnect credential semantics, qualified clock mapping, independent acceptance, measured multi-client load and production admission remain open. `media.dev.stream-session-authority` and J-29 stay OPEN.

### PXD-261 — Bind Media HTTP authority references to current policy decisions

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This closes only the Media-owned meaning of the HTTP `authorityRef`; it does not change Shared identity, establish an identity/delegation provider, grant source rights or consent, approve privileged effects, satisfy qualified review, or admit a route.

**Source basis:** PDP-1 `authority.yaml#sharedVerifiedJwtProjection` already records that `authorityRef` is absent from Shared `VerifiedJwt` and must resolve through current Media policy/evidence. PDP-2 `http-canonical-adapters.yaml#canonicalEnvelope` requires host-attested `tenantId`, `principalId`, and `authorityRef`, while forbidding caller-body authority. Shared `PolicyDecisionRecord` carries `decisionId`, outcome, policy version, matched rules, and a policy context; `PolicyDecision.isAuthoritative()` requires an ALLOW, trusted context, active policy version, and matching rule. Media's STT policy consumer checks authoritative ALLOW decisions against verified tenant/principal and exact request context, then revalidates the separate Media source-rights authority.

**Decision:** For a Media HTTP request, `trustedContext.authorityRef` is the `decisionId` of a current authoritative ALLOW `PolicyDecisionRecord` evaluated for that exact request. Its applied policy reference and matched rule must identify the current applicable Media policy; its trusted context must match the host-verified tenant and principal, bind the canonical Media operation in context attributes, and match the server-resolved target or declared read scope. The host must use the current policy version and recheck or re-evaluate the decision at each privileged effect boundary; an expired, stale, mismatched, or unavailable decision fails closed before lookup or effect. The canonical result echoes the same decision reference for that request. This is a request-scoped policy-evaluation reference, not a durable grant.

**Negative criteria:** Never derive `authorityRef` from JWT permissions, subject, caller headers/body, role labels, or a synthetic identifier. Never treat it as identity, workspace membership/revision, resource rights, consent, delegation, human approval, or effect finality. Never reuse it across a different operation, target, session, or stale policy snapshot. Missing, denied, non-authoritative, expired, unknown, or context-mismatched decisions reject before protected reads or effects. This decision does not make an HTTP route admitted.

**Limits:** This resolves the Media-owned mapping ambiguity and permits source-level adapter validation. Deployed identity/delegation and policy providers, current membership where required, operation-specific authorization bindings, transport-owner review, independent acceptance, and runtime/production admission remain open. `media.dev.http-operation-parity` remains OPEN.

### PXD-262 — Bind one DEV_ONLY synthetic temporal-median fixture

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This selects one deterministic synthetic test fixture only; it does not define a product default, qualify a restoration method, establish source rights, or admit a runtime or release.

**Source basis:** PDP-0 `capabilities.yaml#capabilities/@id=media.enhance.video.temporal-denoise` says no product default, model, or provider is inferred from names, package presence, tests, or documentation. PDP-1 `operations.yaml#capabilityOperationContracts/records/@id=media.operation.capability.media-enhance-video-temporal-denoise/parameterSchema` declares an empty additional-parameter schema. The rendering module implements the bounded `TEMPORAL_MEDIAN_3FRAME_RGB8_V1` profile and documents that local frame-difference/reference measurements are not quality or improvement claims. The existing `TemporalVideoRestorationTest#deterministicImpulseNoiseReferencePreservesVariablePtsAndRationalTimebase` already contains the exact synthetic source and expected-reference fixture described below.

**Decision:** Bind only that named test to `TEMPORAL_MEDIAN_3FRAME_RGB8_V1`: for each RGB8 channel in the explicit 1x1 ROI at the upper-left of each 2x1 frame, select the median of the previous, current, and next frame samples; at the first and last frame, duplicate the nearest frame for the missing temporal neighbor. The fixture has exactly three ordered frames, source artifact/version `source`/`v3`, timebase `1001/30000`, and PTS `0`, `1001`, and `3003`. Preserve frame count/order, 2x1 dimensions, exact PTS and timebase, source version, and every pixel outside the ROI. Select the profile explicitly in the test request and assert its lineage identity and those fixture invariants. This choice binds no other test or request and does not alter PDP-1 or PDP-2 parameters or defaults.

**Negative acceptance criteria:** Do not infer or publish a product, API, UI, or runtime default from this fixture or from the implementation. Do not apply this binding to real/source media or claim restoration quality, denoising effectiveness, motion/detail preservation, or user-visible improvement. The repeated `a`/`b` SHA strings, synthetic rights references, synthetic `allowed(...)` callbacks, and generated reference pixels are test placeholders; they prove no source provenance, rights, consent, policy authorization, independent review, or quality. Exact-reference metrics in this fixture establish only deterministic comparison with its synthetic expected pixels. Do not infer codec, playable-video, provider, external-system, production, or release support.

**Limits:** This decision permits only the named local test to exercise the existing deterministic profile and its preservation invariants. PDP-1's empty parameter schema remains unchanged; PDP-0's no-inferred-default rule remains in force, and PDP-2 is unchanged. No external or qualified approval, source admission, closure, or production qualification is recorded.

### PXD-263 — Require TLS for remote interactive-player origins

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This clarifies the existing interactive-player network-egress guard; it does not admit a hosted player or grant asset rights.

**Source basis:** PDP-2 `recorder-studio-interface.yaml` defines the interactive-demo-player security requirements `content-security-policy`, `signed-bundle-integrity`, and `no-unapproved-network-egress`, and requires a sandboxed player without privileged actions. The player already requires exact host attestation and explicit per-origin capabilities, and renders media without ambient credentials.

**Decision:** Require HTTPS for every non-loopback player-host, asset, and caption origin. Permit HTTP only for loopback local preview at `localhost`, `127.0.0.1`, or `[::1]`. Apply the same URL-origin validation to the host origin and all asset/caption origins. The loopback exception is for local development only and never establishes hosted behavior. HTTPS does not replace exact-origin capability, current host attestation, asset/caption rights, content-integrity verification, or the no-credential sandbox requirements.

**Negative criteria:** Do not permit a remote HTTP origin through a manifest capability or host attestation. Do not treat the loopback exception as runtime admission, a secure remote asset, source-rights evidence, or proof of hosted integrity. Do not forward ambient credentials to any player asset origin.

**Limits:** This decision applies the existing PDP-2 origin/egress security guard to transport security; it does not change P1/P2 definitions or host-admission state. No production admission, remote asset integrity proof, external approval, or release qualification is recorded.

### PXD-265 — Bind the DEV_ONLY J-12 exact-version animation preview read

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This binds only the existing J-12 local preview read; it is not independent PDP acceptance, source-rights approval, canonical project/job lineage, renderer qualification, runtime admission, or release authorization.

**Source basis:** P0 J-12/PXD-254 selects a source-free synthetic animation whose DEV_ONLY render returns one stored MP4 and frame manifest. The existing `DevAnimationPanel` presents the result and exposes the explicit “Load the video (verify bytes first)” action. `DevAnimationPort.readArtifactContent` sends the exact artifact ID and immutable `sha256:<hex>` version to `GET /dev/v1/artifacts/{artifactId}/content` with `If-Match`; `MediaDevArtifactContentRoutes` requires an authenticated owner-scoped DEV_ONLY artifact-read permission and verifies the exact version and stored bytes before releasing content. The UI verifies byte count, media type, and SHA-256 before creating the playback object URL, and `MediaDevExplorerAnimationLiveIT` decodes that preview. PDP-1 already defines the read-only `media.action.inspect-output-preview-and-version` query over exact render outcomes and artifact versions. PDP-2 currently classifies the content route as a supporting byte read, outside PXD-232's seven selected route/SDK operation pairs.

**Decision:** Bind only J-12's existing video preview read to `media.action.inspect-output-preview-and-version` / `media.operation.action.inspect-output-preview-and-version` through the already implemented supporting content route. The artifact ID and version must both come from the exact render result displayed by the same local page; the version is sent as `If-Match`. Tenant and principal come only from the authenticated DEV_ONLY host. Return bytes only when the exact artifact version is available in that owner scope and the stored bytes pass integrity verification. The client must verify the returned size, media type, and SHA-256 against the registered artifact metadata before exposing playback. Missing, stale, foreign-scope, too-large, or integrity-failed content remains unavailable with no preview. Keep PXD-232's seven route/SDK candidate-pair scope unchanged; this remains a supporting local content read, not an added candidate pair.

**Negative acceptance criteria:** Do not preview bytes from the render response before exact-version content readback and digest verification. Do not select a latest artifact version, infer source rights from the TEST attestation, treat preview as approval or acceptance, or claim canonical project/job lineage, external delivery, renderer qualification, or production behavior. This read does not submit or mutate an animation render. Keep channel admission UNBOUND, runtime `NOT_ADMITTED`, and J-12 journey acceptance `OPEN`.

**Limits:** This source-binds only the J-12 local playback read to the existing supporting route and owner-defined read action. It does not change PXD-232's seven-pair contract, add a route or runtime behavior, establish exact API parity, or close J-12. Production source authority, rights, project/job lineage, independent review, and renderer qualification remain open.

### PXD-264 — Bind the DEV_ONLY J-15 simulation result readback

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to make appropriate decisions and continue. This binds one existing local result-inspection action only; it is not independent PDP acceptance, production channel equivalence, external rights approval, scientific qualification, or runtime admission.

**Source basis:** P0 J-15 already selects the PXD-244 undamped-spring development case. The Media DEV_ONLY Explorer already reopens a stored run by its result-artifact identity. PDP-2's owner-defined development-only API candidate records `GET /dev/v1/simulations/{simulationId}` as `media.dev.http.getSimulation` and associates it with the existing PDP-1 read-only query `media.operation.action.inspect-simulation-result`; the candidate's own contract/runtime gates remain open. The launcher enforces the caller's DEV_ONLY artifact-read permission and owner scope. The live Chromium integration test exercises the reopen control and the Java harness independently reads the same result after launcher restart.

**Decision:** For the PXD-244 source-free example, bind only the Explorer's stored-result inspection to `media.action.inspect-simulation-result` / `media.operation.action.inspect-simulation-result` over the existing DEV_ONLY web flow. The selector is the `simulationId` returned for the same run; the host uses the result-artifact identity and authenticated synthetic test tenant/principal. A returned `COMPLETED` or `ABSTAINED` value describes that stored simulation output only. This read action has no P1 machine-state transition and implies no job terminal state, external rights currentness, measured truth, independent solver qualification, or production admission. Keep aggregate J-15 channel equivalence `UNBOUND`, runtime `NOT_ADMITTED`, and journey acceptance `OPEN`.

**Negative acceptance criteria:** Do not bind the PXD-244 POST/run action to the canonical `media.action.submit-simulation` operation: its versioned world/plan request is not the source-free DEV_ONLY request contract. Do not treat test tenant/principal identity as owner or rights authority, infer a state transition from a read, expose another tenant's run, or elevate the simulation label or production eligibility. A missing result remains unavailable; an abstained run stays abstained.

**Limits:** This decision source-binds the local readback action only. It does not resolve the J-15 submit action, all journey-step bindings, independent review, exact channel equivalence, measurement references, or product runtime admission. J-15 remains OPEN.

### PXD-266 — Bind the DEV_ONLY J-14 analytic result readback

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This binds one existing local result-inspection action only; it is not independent domain review, scientific qualification, measurement evidence, external rights approval, runtime admission, or release authorization.

**Source basis:** PXD-252 selects one exact source-free J-14 Newton constant-force example, and P1/P3 already define its analytic oracle and observable values. The real DEV_ONLY launcher stores the result bytes and returns the exact result artifact identity. PDP-2's existing `media.dev.http.getSimulation` candidate maps `GET /dev/v1/simulations/{simulationId}` to the read-only PDP-1 query `media.operation.action.inspect-simulation-result`; the Explorer client and host already implement the same-owner reopen action. `MediaDevSimulationIT` exercises the PXD-252 input and exact stored result, while the Explorer integration test independently exercises owner-scoped reopen and restart for the same route family.

**Decision:** For the PXD-252 J-14 source-free example, bind only inspection of the exact stored result to `media.action.inspect-simulation-result` / `media.operation.action.inspect-simulation-result` over the existing DEV_ONLY web read path. The `simulationId` must be the exact `resultArtifact.artifactId` returned for the same run. Tenant and principal come only from the authenticated synthetic DEV_ONLY test context. A returned `COMPLETED` or `ABSTAINED` describes deterministic model output only; this read creates no P1 state transition and proves no scientific validity, physical-world truth, measurement, external currentness, or job finality. Preserve `ANALYTICAL_ORACLE_DECLARED_ONLY_NO_SOLVER_QUALIFICATION`, `ANALYTICAL_REFERENCE_ONLY`, `productionEligible:false`, runtime `NOT_ADMITTED`, and journey acceptance `OPEN`.

**Negative acceptance criteria:** Do not bind the PXD-252 POST/run request to canonical `media.action.submit-simulation`; its exact versioned world/plan schema does not match the source-free DEV_ONLY request. Do not infer owner identity, rights, currentness, measurement, scientific approval, or solver qualification from the test tenant, analytic oracle, stored result, or readback response. Do not infer a job-state transition from the read. A missing or foreign-scope result remains unavailable; an abstained result stays abstained.

**Limits:** This source-binds only the J-14 DEV_ONLY stored-result inspection. It does not complete the run action, owner-bound source/domain model, independent scientific review, measured reference, channel equivalence, or runtime/production admission. J-14 remains OPEN.

### PXD-267 — Bind the DEV_ONLY J-13 exact GLB download/readback

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This binds one existing local output read only; it is not independent coordinate review, viewer qualification, external rights approval, runtime admission, or release authorization.

**Source basis:** PXD-253 selects one source-free J-13 local GLB profile and fixture lineage. PDP-2 already maps `media.dev.http.getCreativeOutput` (`GET /dev/v1/creative-outputs/{outputId}`) to the read-only PDP-1 query `media.operation.action.inspect-output-preview-and-version`; the existing `/dev/v1/artifacts/{artifactId}/content` route supplies exact-version bytes as a supporting read outside PXD-232's seven route/SDK pairs. The Explorer reopens the exact output ID, reads the registered artifact ID/version, sends that immutable `sha256:<digest>` as `If-Match`, verifies the returned byte count, Content-Type, and SHA-256, and exposes a download. The DEV_ONLY host resolves tenant and principal from authenticated context and enforces owner scope for metadata and content reads. The live browser flow also reopens and verifies the same GLB after restart.

**Decision:** Bind only retrieval and verified download of the exact GLB output from the same PXD-253 local export to `media.action.inspect-output-preview-and-version` / `media.operation.action.inspect-output-preview-and-version` over the existing read paths. The metadata selector is the output ID returned by that export, and the reopened metadata's artifact ID must match it. The content read must use that exact artifact ID and immutable artifact version; the consumer verifies bytes against the registered size, media type, and SHA-256 before download. This consumer reads stored GLB bytes and does not render or view geometry. It creates no P1 state transition. Keep `productionEligible:false`, runtime `NOT_ADMITTED`, and J-13 acceptance `OPEN`.

**Negative acceptance criteria:** Do not substitute a newer output or artifact version; do not expose missing or foreign-scope output/content; do not interpret the digest as an authoritative receipt; do not infer viewer parity, 360-degree support, coordinate qualification, current source rights, durable project/job lineage, or production admission from the local download. Do not add a route, dependency, or PXD-232 route/SDK pair.

**Limits:** This decision source-binds only the DEV_ONLY exact GLB download/readback for PXD-253. It does not complete GLB viewer behavior, durable lineage or authoritative receipt, current real-source rights/runtime authority, independent coordinate review, or full journey acceptance. J-13 remains OPEN.

### PXD-268 — Require standalone Media-native lifecycle event delivery

**Authority:** Delegated Media technical product-owner decision under the user's explicit request to execute the standalone completion plan within the Media source boundary. This is a PDP source successor only; it is not phase acceptance, implementation evidence, runtime admission, Event Plane owner acceptance, or release authorization.

**Source basis:** P0's dependency contract assigns Media ownership of event meaning and distinguishes required native PostgreSQL durability/local delivery from optional Event Plane distribution. P1's nine contracts and the successor event-family map bind each native event to its owner transition/store and record concrete write and payload gaps. The map traces upload creation, artifact registration/dedup, both cancellation paths, stream transitions, and job finalization. The current runtime's `MediaArtifact.version()` is SHA-256-derived, but P1 PXD-049 defines the canonical artifact `versionId` as a stable opaque identity separate from content digest; the runtime value is an implementation observation, not the P1 event identity. `PostgresqlMediaJobStore#create` commits the accepted job and V016 accepted intent together; `commitFinalOutcome` commits supplied terminal intents with attempt/job outcome, while ordinary `update` terminal paths append a distinct V011 Shared publication row. The store transactions for upload, artifact, and stream transitions do not currently include the corresponding V016 intents. PXD-246 source-binds only the accepted-job Event Plane projection.

The canonical job model persists `failureCode` as a string, but this repository has no authoritative closed problem-code registry. This leaves the P1 `registered-stable-problem-code` label unimplementable as an allowlist without inventing one.

**Decision:** Standalone Media requires PostgreSQL-backed native lifecycle event facts and tenant-authorized local retrieval/replay with durable consumer progress. Each required intent commits atomically with its authoritative Media transition; database failure commits neither, and post-commit delivery uncertainty is recoverable without changing canonical job finality. Bind all nine P1 contracts to the Media-native V016 family. Use the P1 event's exact allowed payload and identity fields; current direct payloads that do not match those schemas are BUILD gaps (including upload IDs/byte lengths, cancellation disposition and IDs, stream session/state fields, and terminal attempt/output references). For `media.upload.started`, the first successful persisted upload-session insert is aggregate revision 1; an idempotent request replay is not a transition and emits no second event. This version binding follows `S3PostgresqlMediaArtifactStore#beginWithDisposition`, which reports `created=true` only for the first persisted insert and `false` for an idempotent replay. For `media.artifact.completed`, define one event only for first insertion of a content-addressed artifact row; reuse of an existing row emits no duplicate artifact identity. Its `artifactVersionId` is the exact persisted owner-issued opaque `MediaArtifact.versionId` required by PXD-049, distinct from `MediaArtifact.sha256`; its `byteLength` is `MediaArtifact.sizeBytes()`, and the one-time registration uses `aggregateVersion=1` with event identity `media:media.artifact.completed:{artifactId}:1`. The current writer's SHA-derived `MediaArtifact.version()` does not satisfy this identity contract, so canonical artifact-completed V016 payloads remain a BUILD gap until the artifact store persists and returns `versionId`. The writer must distinguish new insert from dedup reuse inside the store transaction. Keep V011/V014 Shared publication separate, without implied identity equivalence or forwarding, merge, deletion, backfill, or cutover. Existing V043 receipt and tenant-cursor columns retain only their Event Plane bridge meaning; native feed position, local delivery receipt, consumer checkpoint, and effect receipt are separate state and must not reuse `published_at` or Event Plane offsets.

**Terminal attempt and output binding:** P1 `JobAttempt.attemptId` is the versioned opaque projection of the immutable V016 `(tenant_id, job_id, attempt_number)` primary key, using the exact length-prefixed UTF-8 SHA-256 derivation recorded on `media.domain.job-attempt`. This reuses the existing durable unique key without adding a duplicate generated-ID column; if persistence identity changes, retain the v1 projection for existing references or introduce an explicit versioned migration. Lease/fence epochs and provider receipts never affect attempt identity. An attempt exists only after its row is persisted. A cancellation confirmed before attempt allocation is a job-level terminal transition with no `attemptId`; omit the field only when the terminal transaction proves there is no V016 attempt and no legacy V011 attempt history, and never synthesize a sentinel attempt. A completed event's `outputVersionRefs` is the complete, sorted, attempt-scoped set of exact same-tenant owner-issued `MediaArtifact.versionId` references committed with attempt/job finality; it represents MediaArtifact outputs only and never provider JSON, inline result values, digests, or other domain objects. Empty is valid only when the operation-specific mapping permits zero MediaArtifact outputs and finalization explicitly records the complete empty set. Existing transcript-only STT and TRANSCODE no-package rules remain as defined above. The VISION and MULTIMODAL mapping is operation-specific in `.product-experience/pdp-1-domain-data/events.yaml#standaloneDeliverySuccessor.terminalOutputVersions.operationVariantMappings`: the 20 typed-inline VISION capability operations each permit exactly zero MediaArtifact outputs and require an explicit complete-empty manifest with terminal attempt/job/V016 intent; `[]` means only that no MediaArtifact version was produced, not that there was no typed inline observation/result, and this decision does not define durable persistence, replay, or readback of that inline value. Preserve P1's `NONPERSISTENT_INLINE_RESULT_VALUE` and no-job/result-join boundary. The two VISION scene-text capability operations (`media.vision.scene-text.region.track`, `media.vision.scene-text.observation.create`) and all seven listed canonical MULTIMODAL capability operations require exactly one committed artifact version on success; empty is invalid. `media.operation.vision-analysis` and the legacy `media.operation.multimodal-analysis` are aggregate/family records, not canonical operation refs, and have no completed-event output mapping. For the per-capability VISION and MULTIMODAL mappings, select only the exact canonical target-operation tuple read from `targetOperationRef` and `targetOperationVersion` in the owner-defined `media.operation.job.submit.v1` request, validated against that request’s `capabilityRef`, typed inputs and profile before acceptance, persisted immutably with accepted job state, and available to terminal finalization and restart/reconciliation. The request’s separate `operationRef` identifies the submit command itself and is not the target operation. Only exact operation-reference/version pairs listed by these mappings are supported; a later operation version does not inherit the earlier output schema or cardinality. An absent, unknown, invalid, or legacy `targetOperationRef` or `targetOperationVersion` leaves these VISION/MULTIMODAL mappings unresolved and suppresses their completed intent; never infer either from `JobType`, `analysisTypes`, request fingerprint or parameters, provider result, child work, or the generic submit-command `operationRef`. Existing TEXT_TO_SPEECH, SPEECH_TO_TEXT, and TRANSCODE-v1 mapping rules remain governed by their declared typed variant/result bindings. The persisted target operation tuple is internal to output mapping and does not change the completed-event payload or the existing accepted-event `operationRef`. Missing/unknown manifests, invalid result schemas, wrong tenant/owner/version, uncommitted outputs, or any empty set for an exactly-one operation fail finalization and suppress the completed intent. For exactly-one mappings, missing artifact writers or exact-version readback also fail closed; for inline VISION, finalization still requires the explicit complete-empty artifact manifest, and terminal readback retains only the existing canonical job status/version guarantee. Never infer an empty success payload. This mapping settles output cardinality, not runtime implementation or qualification.

**Terminal readback authorization order (delegated Media technical product-owner decision):** For `GET /api/v1/jobs/by-lifecycle-ref/{aggregateRef}`, the exact requested public `aggregateRef` is the declared read scope under PXD-261. Evaluate one current PolicyEngine ALLOW for the verified tenant/principal and API operation `media.http.getMediaJobByLifecycleRef` (P1 operation `media.operation.job.lifecycle-ref.read.v1`), bound to that exact `aggregateRef`, before the HTTP handler's aggregate readiness probe or any other persisted store-readiness check, alias resolution, or canonical job read. The handler skips only its aggregate readiness preflight for this exact GET route; the feed service checks its own store readiness after ALLOW, then resolves the tenant-scoped alias and reads the canonical job bound to that same alias. Return the same request-scoped `decisionId` as `authorityRef`. Alias possession alone grants no access, unknown/out-of-scope aliases stay typed 404 after authorization, and raw job IDs never leave the store boundary. This uses PXD-261's declared-read-scope option, avoids a duplicate policy evaluation, and prevents denied requests from probing alias existence.

**E1.3 native-feed binding:** Keep `MediaPublicLifecycleEvent` v1 byte-for-byte compatible and envelope-only. Add `MediaNativeLifecycleFeedRecord` v1 as an additive wrapper with exactly `{recordVersion,event,data}`; `event` is the existing strict v1 envelope and `data` is the P1 event-discriminated payload projection. Map P1 `processing-job` to public `job` and `stream-session` to public `stream` explicitly. For upload, artifact, job, and stream events, the P1 aggregate identifier must equal the corresponding payload identifier (`uploadId`, `artifactId`, `jobId`, or `streamSessionId`); that value is redacted once with purpose `aggregate` and reused as `event.aggregateRef` and the matching `data` field. Redact `eventId`, `tenantId`, `principalRef`, `correlationId`, and optional `causationId` with the existing purpose-separated r1 HMAC contract. Redact `attemptId`, `cancellationRequestId`, `artifactVersionId`, and each `outputVersionRef` with their own stable purposes (`attempt`, `cancellation-request`, `artifact-version`, `output-version`). Preserve only other P1 fields with their declared types; omit optional `contentDigest` from the public feed. Unknown event types, unknown payload fields, purpose mismatch, missing required source identity, or invalid P1 payload fail closed and do not advance delivery state.

For `media.job.failed`, expose the exact persisted canonical `failureCode` only when it matches `^[A-Z][A-Z0-9_]{0,127}$`. Do not translate, synthesize, or expose human-readable failure messages. This closes the field's public shape without claiming membership in a code registry or defining the semantics of individual codes; the canonical job source remains responsible for keeping persisted codes stable.

For `media.stream.closed`, `lastAcceptedSequence=-1` means the newly opened session closed before any zero-based frame was accepted; otherwise the field is the highest accepted sequence. This matches the persisted stream-session invariant and avoids fabricating sequence zero when no frame exists. The event writer copies the committed session value exactly.

For the public envelope, `principalRef` identifies the persisted owner principal of the event's canonical aggregate, not the current caller or worker. Its source is the authenticated principal persisted on the upload, artifact lineage, job, or stream session. `correlationRef` is the persisted origin correlation for the represented lifecycle: upload creation for upload/artifact events, job submission for accepted/completed/failed events, the persisted cancellation request for cancellation events, and stream opening for open/closed events. A later confirmed-cancellation event may use the same persisted cancellation-request origin. Parent-requested child cancellation now persists its canonical request, correlation, and event causation through the typed child dispatcher. Cleanup-only `cancelOwnedJob` calls without an explicit persisted request context remain unmapped and emit no native cancellation intent. Where an operation has no caller correlation, Media creates one at its trusted ingress and persists it with that initial transition; retries reuse the stored value. It is never derived from a request/idempotency key, event bridge, or caller-supplied identity header. Historical rows missing these values remain unmapped and must block a complete feed response until explicitly mapped or quarantined with an owner-defined reset boundary; they are not silently skipped.

Allocate a monotonically increasing `nativePosition` per trusted tenant and lifecycle family by locking/updating the tenant-family head in the same transaction that inserts the V016 intent. A position is only a stable pagination/checkpoint key. It does not establish event time, causality, cross-aggregate order, or order across tenants. Existing rows without a validated native position are not backfilled from timestamps, sequences, or identifier sort. V043 and `published_at` keep their existing bridge meaning.

The first native HTTP surface is `GET /api/v1/lifecycle-events?limit=&cursor=`, `GET /api/v1/lifecycle-events/checkpoint`, `PUT /api/v1/lifecycle-events/checkpoint`, and `GET /api/v1/jobs/by-lifecycle-ref/{aggregateRef}`. `limit` defaults to 50 and is bounded to 1..100. The cursor is opaque, tenant-, authenticated-principal-, query-, and feed-revision-bound; it expires after 15 minutes. Pull is replayable and never advances the checkpoint. An omitted request cursor starts after the acknowledged checkpoint, or at the retained floor before the first ACK. `MediaLifecycleEventPage.v1` returns `authorityRef`, records, and the checkpoint version used for ACK compare-and-set; a nonempty page also returns a server-issued `deliveryReceipt` bound to tenant, principal, fixed group, feed revision, checkpoint version, exact contiguous positions, and immutable event fingerprints, and returns `nextCursor` only when another page exists at the same feed snapshot. A first ACK from an uninitialized checkpoint may start at the retained floor; later ACK ranges must start immediately after the acknowledged native position. A later cursor page cannot be acknowledged across a gap. An empty page has neither token. The checkpoint is keyed by trusted tenant and verified principal under one fixed group, `media.lifecycle.v1`; workers sharing that principal share one position, and callers cannot choose another group. `MediaLifecycleCheckpoint.v1` returns the authority reference, fixed group, version, last acknowledged native position, and resume cursor when one exists. ACK takes `LifecycleCheckpointAck.v1` (`expectedVersion`, `deliveryReceipt`) and returns the checkpoint schema. Same-receipt replay is idempotent; stale or regressing updates conflict; checkpoint readback reconciles a lost ACK response. Delivery receipt does not attest an external consumer effect. Consumers remain at-least-once and must make their own logical effects idempotent. Terminal events remain nonfinal notifications; the lifecycle-ref route resolves a redacted job aggregate reference within the trusted tenant, reauthorizes the exact job read under current policy, and returns `MediaLifecycleJobReadback.v1` with canonical terminal state/version and the committed typed TRANSCODE result when present. Missing or ambiguous alias resolution does not reveal a raw job ID and returns unavailable/not-found according to the current authorization contract.

Every feed pull, checkpoint read/write, and terminal readback requires a current authoritative Media PolicyEngine ALLOW decision whose `decisionId` is the request-scoped authority reference under PXD-261, bound to the verified tenant, principal, exact operation, and target scope. Existing JWT permissions are an additional ingress check and are not a substitute for that decision. The authenticated principal comes only from the verified host context. Missing policy authority, redaction key, required source identity, or current retention boundary fails closed before returning records or advancing state. Cursor expiry or a request below the retained feed floor returns typed `RESET_REQUIRED`; a legacy unmapped event returns a typed unavailable result without advancing past it. The implementation must retain immutable delivery receipts separately from the existing V048 projection/effect receipts.

**Stream transition operation binding:** A `media.stream.opened` fact binds to the existing `media.operation.capability.media-stream-session-open` and `media.action.open-stream` definitions (PXD-260) only for a successful `CREATE_NEW` that commits a new OPEN session and its V016 intent together. `RESUME_EXISTING`, idempotent replay, and a failed session insert do not create a new open fact. A `media.stream.closed` fact binds to `media.operation.capability.media-stream-session-close` and `media.action.close-stream` (PXD-258) only for the committed OPEN-to-CLOSED transition; a repeat close with no transition does not emit another fact. This binds the lifecycle event trigger to existing operation identities and does not accept the broader `media.operation.stream-session` proposal, establish gRPC/session equivalence, or qualify runtime policy or consumer effects.

**E1.3 terminal identity and output binding (delegated Media technical product-owner decision):** The canonical persisted attempt identity is the existing V016 primary key `(tenant_id, job_id, attempt_number)`. Define the P1 `attemptId` as `media-attempt-v1:` followed by lowercase hex SHA-256 of the length-prefixed UTF-8 `tenantId` and `jobId` values and the positive four-byte big-endian `attemptNumber`. This is a deterministic, versioned projection of the canonical row identity: it remains stable across lease/fencing changes and recovery, adds no duplicated ID column, and is never synthesized for a job with no attempt row. Completed events require the exact persisted successful attempt. Failed or confirmed-cancelled events may omit `attemptId` only when the authoritative transaction proves no attempt row was ever created for that job; unavailable, legacy, erased, or ambiguous attempt history remains unmapped and fails closed.

For completed events, `outputVersionRefs` is the complete, attempt-scoped set of committed Media artifact versions produced by that attempt. Each scalar reference is `media-artifact-version:v1:<base64url-without-padding(UTF-8 artifactId)>:<base64url-without-padding(UTF-8 versionId)>`. The artifact ID and version ID are each nonblank, control-free UTF-8 values up to 128 bytes, matching the P1 `opaque-id` and `opaque-version-id` bounds; the canonical reference is at most 369 characters. `versionId` is the owner-issued stable opaque immutable version identity defined by PXD-049 and remains distinct from content digest; never substitute or derive it from SHA-256. Persist the normalized artifact/version relation against `(tenant_id, job_id, attempt_number)` in the same finalization transaction as the successful attempt, terminal job, and V016 intent. References must resolve to same-tenant, same-owner, committed artifact rows at the exact declared `versionId`; sort them by canonical reference and reject duplicates. An empty list is valid only when the owning operation permits zero artifact outputs and the attempt finalizer explicitly records a complete empty output set. A missing or unknown output manifest is never represented as empty. This relation records artifact outputs only; a result held in another canonical domain (such as a transcript revision) is not retyped as a Media artifact. The Java `MediaArtifact.version()` remains a SHA-derived compatibility view, but the `MediaArtifact` record now carries a distinct opaque `versionId` persisted by PostgreSQL/H2 V052 and local manifests; attempt-output persistence and terminal event readback use that exact ID. The joined launcher-to-PostgreSQL FFmpeg package completion, restart, native-feed, terminal-readback, and checkpoint path passes locally; restart-time current-authority recovery after provider success but before finalization remains OUTCOME_UNKNOWN.

**E1.3 operation output-set cardinality:** For the current runtime-owned `TEXT_TO_SPEECH` result-producing path, require exactly one committed same-tenant/same-owner attempt-scoped `MediaArtifact` version; an output-producing success cannot use an empty manifest. For the transcript-commit-ready `SPEECH_TO_TEXT` path, `outputVersionRefs` is the complete set of `MediaArtifact` outputs and may be `[]` because its `TranscriptVersion` is a separate domain object, not a `MediaArtifact`; only a proven transcript commit permits recording that explicit empty set. Missing, unknown, or uncommitted transcript output remains unmapped. TRANSCODE-v1's explicit no-package branch is governed by the operation-specific typed result binding below. VISION and MULTIMODAL cardinality is source-defined per canonical capability in `.product-experience/pdp-1-domain-data/events.yaml#standaloneDeliverySuccessor.terminalOutputVersions.operationVariantMappings`: the 20 typed-inline VISION operations permit exactly zero MediaArtifact outputs and require an explicit complete-empty manifest; `[]` means no MediaArtifact output only and does not assert durable inline-result persistence or readback. The two VISION scene-text operations and seven canonical MULTIMODAL operations require exactly one committed artifact version and reject empty manifests. Aggregate `media.operation.vision-analysis` and legacy-family `media.operation.multimodal-analysis` have no event mapping. These operation-specific mappings may be selected only by the exact canonical `operationRef` validated during job admission, persisted immutably with accepted job state, and available to restart/reconciliation finalization; missing, unknown, invalid, or legacy operation identity suppresses the completed event, with no inference from `JobType`, request fingerprint/parameters, provider result, or child work. Operation-aware empty-manifest finalization for inline VISION and exact artifact writers/readback for the nine exactly-one operations remain implementation gaps.

**E1.4 TRANSCODE v1 result-variant binding (delegated Media technical product-owner decision):** Bind `DELIVERY_PACKAGE` to exactly one committed, same-tenant, same-owner, attempt-scoped `MediaArtifact` version, using the P1 opaque `versionId` reference defined above. A package inherits the source classification and has an absolute expiry no later than the source artifact's expiry; its registration uses stable attempt-scoped idempotency and only the successful attempt's output is included. Zero-output package results and multi-rendition results are invalid for this v1 operation; a future multi-output operation requires a separately versioned operation contract. For `EXPLICIT_DELIVERY_OUTCOME`, define the Media-owned immutable `media.domain.transcode-no-package-result` for the canonical `(tenantId, jobId, attemptId)` tuple, where `attemptId` is the stable P1 projection of the exact persisted V016 attempt primary key. The Media finalizer derives and persists the stable reference `media-transcode-no-package:v1:<exact-P1-attemptId>` and disposition `NO_RECONSTRUCTION_OR_INFERENCE`; provider JSON, spool paths, digests, and external delivery records are not authoritative. It proves no delivery, recipient acknowledgement, or remote finality. `outputVersionRefs` remains artifact-only: the package branch has exactly one matching committed artifact reference; the no-package branch has the typed result and an explicitly committed complete empty artifact set. Missing, unknown, malformed, or mismatched branch/result/manifest fails closed and suppresses the completed intent. The P1 `media.job.completed` payload version is 1.1.0 with optional discriminated `transcodeResult`, required for TRANSCODE-v1; the outer `MediaPublicLifecycleEvent` v1 envelope is unchanged. The additive native feed purpose-redacts the result reference, and authorized terminal readback returns the exact committed typed result. **Implementation status (2026-11-28):** Local runtime registration now binds the successful FFmpeg package to its exact attempt-scoped opaque artifact version, stable idempotency key, inherited classification, source/provider expiry bound, explicit output manifest, terminal payload, feed projection, and authorized readback. PostgreSQL coverage exercises the package and explicit no-package branches, mismatched/absent manifests, and truthful finalization after provider success but failed registration. The cancellation restart integration selector verifies terminal event/feed consumption, durable projection/checkpoint, and terminal readback. A joined standalone integration now verifies real FFmpeg package completion through PostgreSQL/S3, followed by process restart, typed native-feed event, authorized exact terminal readback, and checkpoint ACK/readback with Event Plane disabled. The current local FFmpeg provider still produces only the package branch; explicit no-package is persisted and read back under focused tests but has no current provider production path. A provider success recovered after process death before job finalization remains `OUTCOME_UNKNOWN` because restart does not yet have fresh ingress-authenticated identity and current source-rights evidence; it is not registered or emitted. Local verification does not establish deployed PolicyEngine authorization, production subscriber mapping, Event Plane admission/receipt, full nine-family E1 completion, or release readiness.

The external-effect P1 `media.domain.delivery-outcome` remains separate: it is keyed by delivery request and destination, references an exact output version, and tracks recipient acknowledgement/remote finality. It is not the TRANSCODE no-package result and is never reused. The branch's source identity and finalization contract are defined above; local package/no-package persistence, terminal intent binding, feed projection, and provider readback have focused implementation tests. The joined local launcher-to-PostgreSQL package completion path is now integration-tested; restart-time authority recovery after process death before finalization remains open. VISION/MULTIMODAL output cardinality is source-defined per canonical capability; exact targetOperationRef/targetOperationVersion persistence/resolution, operation-aware finalization, artifact production and exact-version readback remain implementation gaps, while inline VISION persistence/readback is not asserted.

**Source basis:** P0 `media.deliver.transcode` distinguishes a source-derived package from a no-package/no-reconstruction outcome. P1 `media.typed-output.delivery-package-or-explicit-delivery-outcome` requires one opaque versioned reference; P1 `media.domain.artifact-version` requires a stable opaque `versionId` separate from content digest under PXD-049. P1 `media.domain.delivery-outcome` is destination-specific external-effect identity and cannot satisfy the no-package branch. The current local FFmpeg provider path is `launcher/src/main/java/com/ghatana/media/launcher/MediaDevFfmpegTranscodeProvider.java`; it has a typed package stream. The runtime registers that package through the canonical artifact path with attempt-scoped idempotency and a source-bounded expiry, then persists the exact typed result/output manifest and terminal intent; focused launcher and PostgreSQL selectors cover these slices and the explicit no-package store branch. The current provider emits only the package branch. Joined launcher-to-PostgreSQL package completion, process restart, native feed, exact terminal readback, and checkpoint verification pass locally; fresh current-authority recovery after provider success but before finalization remains unverified and fails closed.

For either TRANSCODE branch, an absent, unknown, malformed, or mismatched branch/reference remains unmapped and suppresses the completed native event while preserving any independently proven core job finality. Never infer an artifact version ID or no-package outcome reference from a spool path, digest, provider JSON, or uncommitted object. Do not create a universal polymorphic artifact table or place external DeliveryOutcome references in `outputVersionRefs`.


**Parent-requested child cancellation binding (delegated Media technical product-owner decision):** Apply this rule only when the exact parent has a persisted `media.job.cancel_requested` request and its matching committed P1 intent, and the active child belongs to that request's exact source-defined child snapshot. For each live same-tenant/same-principal child, derive a stable child `cancellationRequestId` as `media-child-cancel-v1:` plus lowercase hexadecimal SHA-256 of the four-byte-big-endian-length-prefixed UTF-8 tuple `(tenantId, parentJobId, parentCancellationRequestId, childJobId)`. This child-scoped identity is stable across retries and recovery; do not derive it from the child submission request ID, attempt number, fencing token, mutable job version, or provider receipt. Persist the exact parent reason and `originCorrelationId` on the child cancellation request. The child's `media.job.cancel_requested` intent uses that persisted origin correlation and sets `causationId` to the exact persisted parent `media.job.cancel_requested` event ID. Bind the child request to its exact current job version and attempt/fence under the existing cancellation authority. Commit the child request and P1 intent atomically before asking its provider to stop. `REQUESTED_NOT_FINAL` remains nonterminal until the child-specific provider confirms its stop effect or authoritative no-dispatch proof exists; a provider success/failure or any other terminal state is not rewritten as cancellation. A missing, foreign, or already-terminal child creates no child cancellation event and does not rewrite its history. Timeout, partial fanout, ambiguous submission, deadline, and readback cleanup are not parent cancellation: they do not inherit the parent request identity, reason, correlation, or event and require a separate source-defined cleanup identity before native cancellation publication.

**Source basis:** `.product-experience/pdp-1-domain-data/operations.yaml#individualOperationContracts/records/@id=media.operation-slice.cancel-job/ownerDefinition/childCancellationRule`, the persisted parent request and deterministic event identity in `MediaRuntime#requestJobCancellation`/`#cancellationRequestEventId`, and the exact-child snapshot/cancellation order already defined for parent cancellation.

**Implementation boundary:** `MediaRuntime` now carries persisted parent cancellation context through `MediaChildJobDispatcher` and binds the child request to a deterministic child-scoped ID, inherited origin correlation/reason, and parent event causation. Focused launcher/provider tests and one PostgreSQL restart selector verify a durable nonterminal child request, same-key replay without a duplicate request intent, and request readback after restart. The selector does not qualify current PolicyEngine or attempt/fence revalidation before provider stop, child-specific terminal proof, production subscribers, or standalone delivery; cleanup-only callers remain separate.

**E1.3 `occurredAt` meaning (delegated Media technical product-owner decision):** P1 `occurredAt` is the authoritative, event-specific Media transition timestamp selected by its owning runtime/store path, encoded as RFC3339 UTC and persisted atomically with the state and V016 intent. The timestamp is not an exact database COMMIT/WAL timestamp; the transaction commit determines whether the state and event exist, while the event retains the transition time selected before or inside that transaction. For PostgreSQL source writers, upload-started and artifact-completed use the database timestamp sampled for first insertion; job-accepted uses persisted `ProcessingJob.createdAt`; cancel-requested uses the reservation transaction timestamp (the request record's `requestedAt` remains a separate application-sampled value); stream-opened/closed use the database timestamp copied into the session transition; completed/failed/cancelled use persisted `ProcessingJob.completedAt`. These values are written with their corresponding state and native intent in one transaction. Aggregate version provides aggregate-local order and native position provides tenant/family feed position; `occurredAt` provides neither ordering nor causality.

**Source basis:** `S3PostgresqlMediaArtifactStore#beginWithDisposition` and artifact finalization, `MediaRuntime#submitJob`, `PostgresqlMediaJobStore#updateWithCancellationRequestIntent` and `#commitFinalOutcome`, `PostgresqlMediaLifecycleOutboxWriter#bindTerminalOrigin`, and `PostgresqlMediaStreamSessionStore#createWithLifecycleIntent` and `#transition`.

**Negative criteria:** Do not label `occurredAt` as database commit/WAL time, use it as a feed cursor or total-order key, replace the stored transition timestamp with a post-commit observation, or silently fall back to a generic clock when the authoritative transition timestamp is missing. Preserve the distinction between cancellation-request `requestedAt` and the reservation transition's `occurredAt`.

**Negative criteria:** Do not treat family assignment as proof that all nine V016 writes, payloads, native feed/checkpoint, public-v1 mapping, consumer effects, or runtime guarantees are implemented. Do not change the public-v1 envelope, emit a second artifact event when upload completion reuses an existing content-addressed row, silently skip an unmapped legacy event, or infer `principalRef`/`correlationRef` from a bridge, request ID, or caller identity header. Do not reinterpret V011 as a native Media event, feed it into V016, reuse V043/`published_at` as local progress, infer V011/V016 equivalence, or treat a feed position as causal ordering. Do not advance a checkpoint on pull, accept a cursor for another tenant/principal/query/revision, accept checkpoint regression or a skipped position, or infer an external effect from a delivery receipt. Do not make Event Plane availability a standalone startup or processing prerequisite, treat its receipt as local delivery or consumer effect, or infer owner acceptance/admission from PXD-246. Do not derive `attemptId` from a job/request ID, attempt zero, fencing token, provider receipt, or mutable job version; do not omit it when a persisted attempt exists or treat missing/ambiguous history as a no-attempt case. Do not infer an artifact version ID or no-package outcome reference from provider JSON, spool paths, content digests, an input artifact, an uncommitted upload, or lineage without exact attempt linkage; do not substitute SHA-derived `MediaArtifact.version()` for PXD-049 `versionId`; do not convert missing, unknown, malformed, or mismatched variant evidence to `outputVersionRefs: []`. Do not treat a DELIVERY_PACKAGE as successful without exactly one committed same-tenant/same-owner artifact at its exact P1 opaque versionId. Do not co-opt external-effect `media.domain.delivery-outcome`, claim delivery/recipient proof from the no-package result, or accept an empty output list without the typed result and explicit complete manifest. Do not permit zero or multiple package artifacts for TRANSCODE v1, map aggregate/family VISION or MULTIMODAL refs or unlisted capability operations as canonical, for VISION and MULTIMODAL, infer the canonical target operation/version from JobType, `analysisTypes`, request fingerprint/parameters, provider result, child work, legacy data, or the generic submit-command `operationRef`, treat empty inline VISION refs as absence of observations or durable-result proof, or include raw media or other prohibited sensitive content.

**Limits:** This successor source-defines the native record, event mapping, pull/cursor/checkpoint, identity/redaction, authorization, and readback contracts. Per-event V016 write/payload parity, implementation, actual installed PolicyEngine and secret configuration, retention duration/hold behavior, independent review, runtime qualification, task completion, and release readiness remain open. Event Plane external acceptance/admission remains separate; no production eligibility or release readiness is claimed.

**Implementation update (2026-11-29):** `PostgresqlMediaJobStore#updateInternal` now commits the P1 `media.job.failed` V016 intent atomically with pre-dispatch `ACCEPTED`-to-`FAILED` when the exact persisted P1 accepted origin exists. The terminal writer reconstructs the payload from persisted job/origin/attempt state and fails closed on ambiguous attempt history; legacy rows without a P1 accepted origin retain V011-only publication. The focused PostgreSQL regression passes 1/1; stream open/close event triggers now bind to the existing P1 operation identities. Evidence: `docs/development/evidence/media-e1-predispatch-terminal-failure-2026-11-29/manifest.json`. This is local implementation evidence only; remaining producer/readback, native subscriber authority/effect, V011/V016 ownership, optional bridge admission, and release gates remain open.

**E1.2 service artifact size bound (delegated Media technical product-owner decision):** Cap new upload requests, persisted upload sessions/progress, artifact completions, and their P1 lifecycle `expectedByteLength`/`byteLength` at 2 GiB (`MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES`) to match PDP-0's upload capability and PDP-1's `begin-upload` contract. Preserve the previous 1 TiB maximum for `MediaArtifact.sizeBytes` readback and replay so previously committed artifact metadata remains observable; this read compatibility does not admit new artifacts above 2 GiB. A deployment may configure a lower `MEDIA_MAX_ARTIFACT_BYTES`, which applies to resumed sessions at append and completion after restart. The S3 writer also enforces the 10,000-part limit before every part upload; at the product maximum, 5 MiB minimum parts require at most 410 full-sized parts. Increasing the product maximum requires the owning PDP-0/PDP-1 semantic revision and a verified S3 multipart strategy.

**Negative criteria:** Do not truncate or coerce declared or committed byte lengths, bypass deployment-level `MEDIA_MAX_ARTIFACT_BYTES`, or infer operation admission from the lifecycle envelope. Reject new sessions, append attempts, and completion attempts above the active deployment cap; abort multipart finalization when a legacy open-session manifest exceeds the service maximum or S3 part limit. Do not reject committed legacy artifact metadata solely for exceeding 2 GiB; reject readback values above the prior 1 TiB wire maximum or beyond safe client integer precision. A metadata bound alone is not evidence of upload completion or storage qualification.

**Implementation update (2026-11-29):** The write limit now comes from one runtime-contract constant and is enforced by runtime configuration and the PostgreSQL/S3 store. The default, `.env.example`, OpenAPI upload/session schemas, lifecycle payload schemas, and canonical TypeScript upload bounds use the PDP 2 GiB boundary; artifact metadata readback retains the historical 1 TiB ceiling. Resumed sessions are checked against the active deployment cap before append and completion. Focused checks accept the exact new-write boundary and legacy readback range; the provider guards S3 part numbering, and config permits a lower deployment limit. This implementation evidence does not change PDP acceptance or production admission.

### PXD-269 — Require current source authority for J-20 recovered package completion

**Authority:** Delegated Media technical product-owner decision under the user's request to execute the standalone completion plan and explicit delegation to choose a long-term P1 terminal identity/output contract. This is a narrow successor for J-20's restart recovery semantics; it is not production admission or release approval.

**Source basis:** PXD-256 binds the DEV_ONLY J-20 restart example, including completion from an exact provider receipt after output commit. PXD-268 and the P1 `delivery-package-or-explicit-delivery-outcome` mapping require a current authenticated owner and source-rights evidence before canonical package registration; the exact P1 package result is a committed same-tenant artifact `versionId` with a complete attempt output manifest. `MediaRuntime#resolveExpiredAttemptFromProvider` correctly refuses to register a recovered TRANSCODE package when restart has no ingress-authenticated identity or current source evidence. A provider receipt, job/attempt identity, spool path, or output digest is not that authority.

**Decision:** Preserve PXD-256 as historical evidence and bind its current J-20 successor as follows: recovered TRANSCODE success may become COMPLETED only when the exact provider receipt, fresh ingress-authenticated tenant/principal, current source-rights evidence, canonical package registration, complete output manifest, and exact terminal readback all succeed. If restart lacks current source authority, retain `OUTCOME_UNKNOWN` and the exact private provider receipt/output; do not register or expose a package, emit a completed intent, or redispatch. The current DEV_ONLY fixture has no source-defined current-authority recovery action, so its committed-output-after-restart case verifies this fail-closed branch. The positive authorized-recovery case remains OPEN until a canonical source-bound path supplies current evidence.

**Negative criteria:** Never infer current authority from the persisted submitter identity, an old token/policy decision, `attemptId`, request ID, provider receipt, spool path, or content digest. Do not report a package when registration/output-manifest binding is absent; do not relabel a provider-produced package as the explicit no-package result; do not emit completion or redispatch while authority is unresolved. This decision does not grant provider eligibility, owner acceptance, production runtime admission, or J-20 completion.

### PXD-282 — Bind exact J-20 recovered-result reconciliation

**Authority:** Delegated Media technical product-owner decision under the user's explicit authorization for appropriate follow-up tasks. This defines only a request-bound recovery command for J-20; it does not grant source rights, approve a provider, or admit a production route.

**Source basis:** PXD-269 and the current J-20 P0/P3 contracts permit `COMPLETED` only when the exact provider receipt, fresh ingress-authenticated tenant/principal, current source-rights evidence, canonical package registration, complete output manifest, and terminal readback all agree. P1 `media.operation.action.check-job-outcome` is a read-only query, while P1 `media.operation-slice.retry-job` requires separate reconciliation before retry and forbids retrying an unknown effect. No P1 command binds a fresh authenticated request to the exact recovered attempt and package-finalization effect. The runtime already contains bounded delivery-package registration, output-manifest construction, and fenced expired-attempt resolution; this successor makes their permitted request boundary explicit.

**Decision:** Define the distinct P1 command `media.operation-slice.reconcile-job-outcome` and P3 action `media.action.reconcile-job-outcome`. It accepts only the stable job ID, request ID, and required expected current job version; tenant and principal come from the authenticated host context. The host resolves the one exact persisted recovered attempt within that scope and fence, rejects missing or ambiguous attempts, and binds its attempt ID into the request fingerprint and result. It must independently obtain the exact provider finality receipt and a fresh current source-rights decision for the exact persisted source artifact version. Only then may it use the existing `media-job/T04` `OUTCOME_UNKNOWN → RECONCILING` edge and `media-job/T05` `RECONCILING → COMPLETED` edge, with the current fence checked atomically at registration and terminal commit. It validates the same attempt, provider output, complete output manifest, package registration receipt, and exact terminal readback. Matching same-request replay returns the identical terminal result. This command never dispatches or creates a new attempt and is separate from both the read-only outcome query and retry.

If any identity, receipt, source-rights decision, provider result, output, version, fence, package registration, or readback is missing, stale, denied, contradictory, mismatched, or unavailable, preserve `OUTCOME_UNKNOWN`; retain provider output as private, do not register or expose a package, emit no completed event, and do not redispatch. A differing payload under the same idempotency identity conflicts without mutation. A supporting DEV_ONLY transport may exercise the contract, but canonical `/api/v1` semantics remain unchanged and production admission remains `NOT_ADMITTED`.

**Negative criteria:** Never accept caller-asserted tenant/principal, attempt ID, source rights, policy, provider receipt, output manifest, artifact version, or terminal status. Never infer authority from the original submitter identity or persisted identifiers. Never convert an unknown provider result into a successful package, repeat provider work, or treat a read-only status query as this command. Never weaken the exact current-fence, current-rights, or readback requirements.

**Limits:** This is a definition-only command contract. It does not create current source-rights observations, authenticate real owners, qualify providers, approve independent acceptance, admit the DEV_ONLY or canonical runtime, or close J-20. PXD-269's fail-closed branch remains authoritative whenever the required current evidence is unavailable.

### PXD-270 — Persist scene-text observations as reference-only Media artifacts

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to decide and continue. This resolves only the P1 output identity/content ambiguity for `media.operation.capability.media-vision-scene-text-observation-create` v1; it does not admit execution, a DI provider, or production effects.

**Source basis:** P0 `media.vision.scene-text.observation.create` defines a reviewable observation that binds the supplied public Document Intelligence result to video/frame and time/region context; creating the observation is distinct from recognizing or validating text. P1 `operations.yaml` requires one typed success output and P1 `events.yaml` maps this operation to exactly one committed output version. The existing P1 output-type crosswalk incorrectly classifies the shared `timestamped-scene-text-observation-with-source-reference` output as transient even though the operation result is artifact-backed.

**Decision:** For only `media.operation.capability.media-vision-scene-text-observation-create` v1, success produces exactly one immutable, owner-issued `MediaArtifact` version using the existing `media.domain.artifact` and `media.domain.artifact-version` identities; add no table or domain identity. Bind that output to the bounded, versioned, reference-only JSON content contract `media.vision.scene-text-observation.v1`, MIME `application/vnd.ghatana.media.scene-text-observation+json`, with a maximum content length of 65,536 bytes. The content carries Media `observedAt`, the exact tagged `input1` video/frame reference, the exact `input2` time-range ticks and `clockDomainRef` plus the optional region coordinates and `coordinateSystemRef` unchanged, and the exact `input3` public-DI `artifactId`/`versionId`. Require `input2.timeRange.start < input2.timeRange.end`; both values remain ticks in the declared clock domain, with no implicit unit conversion or clock qualification. The result reference must carry the exact content schema ref and MIME, plus the committed owner-issued artifact/version and byte length.

The content records references only. It does not copy recognized text, OCR blocks, DI payload, crops, or raw media. It is a reviewable reference observation, not validated text, ground truth, or proof of source relation or rights. This content schema applies only to `observation.create`; `media.vision.scene-text.region.track` shares the generic output artifact/version identity but has distinct content semantics and remains unresolved by this decision.

**Metadata amendment:** Media assigns the content `observedAt` once, at the first durable acceptance of the exact operation request, and persists and reuses that value for retries and recovery of the same idempotency identity. It means acceptance and reference-binding time; it is not source-media time or external Document Intelligence time. Before success, both `input1` (video/frame) and `input3` (public-DI result) must resolve to exact authorized current owner versions. An unresolved frame reference fails closed. The committed observation artifact inherits the most restrictive classification of those exact input versions and expires no later than the earliest exact input expiry; missing input authority, classification, or expiry prevents a successful artifact.

This output is explicitly a **reference-only, non-derived observation**: it copies the declared references and context only, contains no copied source content or correction, and makes no source relationship claim. It therefore creates no source-derived lineage edge. This operation-specific classification preserves the existing lineage rule for derived content; it does not apply to the separate `region.track` operation.

**Negative criteria:** Do not add a scene-text-specific artifact table/domain identity; derive or substitute `versionId`; accept empty or uncommitted output; copy text, DI result payloads, crops, or media bytes; infer text correctness, ground truth, source consumption, lineage, rights, or qualification; convert the declared time ticks or claim a qualified clock; or apply this content schema to `region.track`.

**Limits:** `implementationState` and `runtimeAvailability` remain UNKNOWN, `qualificationState` remains NOT_EVALUATED, and `executionAdmission` remains NOT_ADMITTED. This source decision resolves the narrow P1 output definition only; it does not approve DI egress, provider/model/license, rights/consent/policy, runtime implementation, acceptance, closure, or release.

### PXD-271 — Separate opaque version identity from content digest in DEV_ONLY J-12/J-13 reads

**Authority:** Delegated Media technical product-owner decision under the user's explicit authorization to record this narrow successor. It changes only the existing DEV_ONLY J-12 animation preview and J-13 GLB readback request binding; it is not independent PDP acceptance, source-rights approval, runtime admission, or release authorization.

**Source basis:** PDP-1 `media.domain.artifact-version` and PXD-049 define `artifactVersionId` as a stable opaque identity distinct from the content SHA-256; equal digests do not alias distinct versions. PXD-265 and PXD-267 bound the J-12/J-13 supporting content route but incorrectly put the digest-derived `sha256:<hex>` value in `If-Match` as the artifact-version identity. The existing DEV_ONLY `/dev/v1/artifacts/{artifactId}/content` route accepts the correct split request: opaque `versionId` query parameter and a strong `If-Match: sha256:<digest>` validator. The consumer already verifies exact bytes, size, and media type before playback/download.

**Decision:** For only the existing J-12 PXD-254 animation preview and J-13 PXD-253 GLB download, request `GET /dev/v1/artifacts/{artifactId}/content?versionId=<opaque artifactVersionId>` and send the registered content digest as `If-Match: sha256:<hex>`. The path artifact ID, opaque version ID, and digest must all come from the same exact result/reopened metadata and identify the same stored version. Tenant and principal continue to come only from the authenticated DEV_ONLY host. Consumers expose no bytes until size, Content-Type, and SHA-256 verification succeeds. Missing, stale, mismatched, foreign-scope, unavailable, oversized, or integrity-failed content remains unavailable. Keep the route a supporting read outside PXD-232's seven route/SDK pairs; add no route or operation. PXD-049 and all P1 canonical identity semantics remain unchanged. The canonical `/api/v1` API and its response shape remain unchanged. Keep runtime `NOT_ADMITTED` and J-12/J-13 acceptance `OPEN`.

**Negative criteria:** Do not put a digest in `versionId` or treat an opaque ID as a digest/ETag; do not select a latest version or permit mismatched artifact/version/digest bindings; do not change canonical `/api/v1`, P1 operation/result schemas, or PXD-232's pair count; do not infer rights, approval, lineage, qualification, or production behavior from the DEV_ONLY read.

**Limits:** This successor repairs only the DEV_ONLY request identity for the two existing reads. It does not alter artifact-version identity, general route compatibility parsing, production routes, runtime admission, owner-rights authority, renderer/GLB qualification, or journey acceptance. PXD-265 and PXD-267 remain immutable historical decisions; this successor supersedes only their content-read parameter binding.

### PXD-272 — Resolve exact owner source metadata for the DEV_ONLY timeline selector

**Authority:** Delegated Media technical product-owner decision under the user's explicit authorization for this narrow DEV_ONLY source-definition successor. This is not independent PDP acceptance, source-use approval, route admission, Shared workspace authority, or release authorization.

**Source basis:** P0 `media.artifact.inspect` already permits an owner-supported current-version selector but its typed input slot was exact-version-only. P1 `media.domain.artifact-version` separates opaque `artifactVersionId` from SHA-256; exact-version inspection remains distinct from an owner-current metadata selector. The DEV_ONLY timeline client cannot obtain `artifactVersionId` from canonical `GET /api/v1/artifacts/{id}`, whose P3 response intentionally omits it. Project timeline editing already checks owner scope and exact version identity. P1 `media.operation-slice.attach-source-asset` and the P2 project-render source-use rule retain the separate current-rights/effect checks.

**Decision:** For the J-18 `media.view.compose-media` timeline source selector only, bind `GET /dev/v1/projects/{projectId}/source-artifacts/{artifactId}/metadata` to P1 `media.operation-slice.inspect-project-source-metadata` and the distinct P3 action `media.action.select-project-source-version`. Each request requires verified host tenant/principal, current project-read permission for that exact project, and current `media:artifact:read` permission for the exact owner artifact. Resolve one stored artifact record and return its exact opaque `artifactVersionId` and SHA-256 as separate values with bounded file metadata and `observedAt`. This is a selector observation only; it does not complete the full `media.artifact.inspect` success output, including integrity/lifecycle disposition. A later read is a new observation; the screen retains the previously selected exact tuple until the user explicitly reselects. Omit bytes, `objectReference`, and unrestricted metadata. Use `versionId` as identity and SHA-256 only as the matching content validator; any later DEV_ONLY content read follows PXD-271's `?versionId=<opaque ID>` plus `If-Match: sha256:<digest>` contract.

**PDP bindings:** Reuse P0 `media.artifact.inspect` and correct its typed input to include this explicitly owner-supported selector; add no capability or journey, and keep its acceptance criterion bounded to the metadata observation. Preserve exact-version `media.action.inspect-source`; add `media.action.select-project-source-version` for the project-scoped owner-current selector. Add the distinct P1 owner-defined query without changing canonical `getMediaArtifact` or the exact-version `inspect-artifact-version` contract. Bind the route in P2 as an excluded supporting read outside PXD-232's seven route/SDK operation pairs, and bind the new action only to the J-18 timeline selector in P3. Keep `media.operation-slice.attach-source-asset`, current source-use rights, consent, retention, policy, and render authority checks at their existing effect boundaries; the metadata route proves none of them. The canonical `/api/v1` routes and response shapes remain unchanged.

**Negative criteria:** Do not treat project membership as artifact-read permission; accept caller-supplied tenant/principal; substitute a latest alias after the observation; use a digest as `artifactVersionId`; pair an ID and digest from different stored versions; expose bytes or `objectReference`; or treat metadata, `media:artifact:read`, historical rights references, or project ownership as current processing/render/delivery authorization. Missing, foreign, stale, incomplete, or unavailable scope remains unavailable; absent or mismatched version/digest metadata is never repaired by substitution.

**Limits:** The operation, route, and screen remain DEV_ONLY and `NOT_ADMITTED`; J-18 and the project-timeline development task remain `OPEN`. Independent PDP review, Shared project membership and identity authority, current project-scoped source-use policy, renderer admission, and release qualification are not claimed. PXD-232's seven candidate operation pairs and canonical `/api/v1` remain unchanged.

### PXD-273 — Bind the DEV_ONLY J-15 spring run to a dedicated action

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to define this narrow successor and continue. This binds one source-free DEV_ONLY simulation example; it is not independent PDP acceptance, scientific qualification, runtime admission, or release authorization.

**Source basis:** PXD-244 is the source of truth for the exact undamped-spring input and analytic oracle: mass `0.5 kg`, spring constant `200 N/m`, damping `0 kg/s`, initial position `0.1 m`, initial velocity `0.3 m/s`, duration `2 s`, and conserved spring energy `1.0225 J`, with its existing positive and negative constraint cases. The existing DEV_ONLY `POST /dev/v1/simulations` route accepts a source-free `{requestId, scenario}` request and persists an immutable result with optional plot siblings. P1 `media.operation.action.submit-simulation` remains a distinct canonical command for versioned world/plan admission with asynchronous job semantics.

**Decision:** Bind this exact PXD-244 example to the planned action `media.action.run-dev-only-simulation` and the supporting P1 operation `media.operation-slice.run-dev-only-simulation`. The closed request object has exactly `requestId` and `scenario`; tenant and principal come only from the authenticated DEV_ONLY host, and the current `media:project:dev:write`, `media:artifact:read`, and `media:artifact:create` permissions are required. Scope idempotency by trusted tenant/principal and `requestId`, fingerprint the canonical exact request, return the original stored output without a second solver or registration effect on an exact replay, and conflict when the same identity is reused with a changed payload. Bind the response to the exact stored result artifact and any optional exact-version plot siblings; result reopening uses the returned result-artifact identity and never a latest-version alias. The operation is DEV_ONLY, has only `COMPLETED` or `ABSTAINED` simulation outcomes, and preserves PXD-244's deterministic-model-output label and `productionEligible:false`. Canonical equivalence to `media.operation.action.submit-simulation` is `NOT_ESTABLISHED`; that operation's request and asynchronous job semantics remain unchanged. Keep PXD-232's seven route/SDK pairs and canonical `/api/v1` unchanged. J-15 remains `OPEN`, and runtime remains `NOT_ADMITTED`.

**Negative criteria:** Do not accept caller-supplied tenant or principal; do not turn the project-write permission into a project mutation or project/job finality; do not infer source rights, Shared membership, measurement, scientific qualification, or production eligibility. Preserve PXD-244's `CONSTRAINT_VIOLATED` abstention and no-trace/no-plot negative case, and never expose a successful simulation artifact for invalid, stale, failed, or ambiguous inputs. A timeout or unconfirmed effect remains `OUTCOME_UNKNOWN` and is reconciled with the same identity and payload.

**Limits:** This successor binds one planned J-15 action and one DEV_ONLY supporting operation to the PXD-244 example. It does not change the canonical P1 operation, its request or async semantics, the canonical API, PXD-232's pair count, or any project/job state. P3 action definition/review and journey acceptance remain separate; no Shared membership, source-rights, measurement, qualification, production, or runtime-admission claim is made.

### PXD-275 — Bind the existing DEV_ONLY source metadata selector to J-01 project context

**Authority:** Delegated Media technical product-owner decision under the user's explicit authorization for the narrow J-01 source metadata binding. This is not independent PDP acceptance, source-use approval, route admission, Shared workspace authority, or release authorization.

**Source basis:** PXD-272 defines the existing `GET /dev/v1/projects/{projectId}/source-artifacts/{artifactId}/metadata` read for J-18 only. J-01 already resolves trusted identity/workspace, lists authorized projects, creates one empty versioned project, and inspects its exact head. The existing P1 `media.operation-slice.inspect-project-source-metadata`, P2 DEV_ONLY route, and P3 `media.action.select-project-source-version` provide the bounded owner metadata observation. J-01's project-create operation and empty initial revision do not attach source media, and the canonical `/api/v1` artifact response intentionally omits the opaque version ID.

**Decision:** Bind the same existing metadata read as an optional, user-invoked source selector in the already-open J-01 project context, after identity/workspace and project authority are established. Reuse the existing P1 query, P2 route and P3 action; add no journey step, action, operation, route, or surface. On every request, derive tenant/principal from the verified DEV_ONLY host, require current `media:project:dev:read` at the route guard and current `media:artifact:read` for the owner artifact, and resolve the project/workspace and artifact within the same owner scope. A foreign project returns 403; an absent or foreign owner artifact returns 404. Return only bounded metadata including `scope=DEV_ONLY`, `observedAt`, the opaque `artifactVersionId`, and its separate SHA-256 from one stored artifact record. Preserve the exact selected version/digest tuple until explicit reselection. This query does not mutate the project, populate the empty initial revision, attach an artifact, return bytes or `objectReference`, or establish source-use rights, availability, consent, or effect authority. Keep the P2 route outside PXD-232's seven route/SDK pairs, keep canonical `/api/v1` unchanged, and retain runtime `NOT_ADMITTED` and J-01 acceptance `OPEN`. PXD-272 remains limited to J-18.

**Negative criteria:** Do not add a step or make project creation depend on a source artifact; do not use project membership as artifact-read or source-use authority; do not accept caller-supplied tenant/principal; do not merge opaque version identity with SHA-256, substitute a later version, or pair values from different records; do not expose bytes or `objectReference`; and do not infer processing/render/delivery authorization from metadata or project ownership.

**Limits:** This successor adds only the optional J-01 binding to the existing DEV_ONLY selector. It does not change PXD-272, the P1 operation, canonical `/api/v1`, PXD-232's pair count, project creation semantics, runtime admission, independent review, J-01 acceptance, or release qualification.

### PXD-274 — Align the PDP-0 J-15 development evidence label

**Authority:** Delegated Media technical product-owner decision under the user's explicit instruction to make appropriate bounded decisions and continue. This corrects one source label for the existing DEV_ONLY J-15 example; it is not independent PDP acceptance, scientific qualification, measurement evidence, runtime admission, or release authorization.

**Source basis:** PDP-0 `journey-catalog.yaml#journeys/@id=J-15/developmentOnlyExample/primaryHosted` names the output label `SIMULATED_MODEL_OUTPUT_NOT_MEASUREMENT_EVIDENCE`, while its source decision PXD-244 and the exact P1 DEV_ONLY operation both require `DETERMINISTIC_MODEL_OUTPUT_NOT_MEASUREMENT_EVIDENCE`. The operation-specific label is a descriptive provenance classification and does not imply measurement, scientific qualification, or production eligibility.

**Decision:** For only the existing source-free PXD-244 primary hosted example, use `DETERMINISTIC_MODEL_OUTPUT_NOT_MEASUREMENT_EVIDENCE` as the exact evidence-class value. The scenario, analytic oracle, positive and negative constraints, source-free scope, `productionEligible:false`, and all PXD-244 exclusions remain unchanged. Update the PDP-0 example and its P1 source trace to identify this correction. PXD-244 remains authoritative for the exact input and oracle; PXD-273 remains authoritative for the dedicated DEV_ONLY action and operation binding.

**Negative criteria:** Do not interpret the label as empirical measurement, calibrated-model evidence, independent scientific qualification, source-rights proof, or production eligibility. Do not change canonical simulation semantics, the DEV_ONLY request/result shape, solver behavior, or any other journey's evidence class.

**Limits:** This resolves only the inconsistent PDP-0 label for the one J-15 primary hosted example. Runtime/SDK consistency, P3 journey binding and independent PDP review remain separate; J-15 remains `OPEN` and runtime remains `NOT_ADMITTED`.

### PXD-276 — Bind DEV_ONLY exact-version artifact metadata inspection

**Authority:** Delegated Media technical product-owner decision under the user's explicit authorization to define this bounded successor and future appropriate tasks. This defines one DEV_ONLY metadata-only read and source-free CLI path; it is not independent PDP acceptance, owner receipt, production admission, or release authorization.

**Source basis:** P1 `media.operation-slice.inspect-artifact-version` already requires exact `artifactId` plus opaque `artifactVersionId`, trusted host tenant/principal, current artifact-read authority, and a metadata-only result with recorded integrity/lifecycle disposition at `observedAt`. P2 `media.cli.command.artifact-get.v1` already binds that exact closed request/result schema and `--request-json`, but has no route or exact P3 action binding. P3 J-02 step 5 already binds `media.action.inspect-source` to the same operation and exact artifact-version identity; P0 declares the CLI channel applicable to `media.artifact.inspect`. The persisted owner artifact record supplies the opaque version ID, content type, and size from one exact row. Current source has no integrity/lifecycle evidence record keyed by that opaque version ID.

**Decision:** Bind only local-development `ghatanamedia-api-dev artifact get` and `media.cli.command.artifact-get.v1` to `GET /dev/v1/artifacts/{artifactId}/metadata?versionId=<opaque artifactVersionId>`. This supporting route is DEV_ONLY, loopback-only, requires a signed DEV_ONLY host identity and current `media:artifact:read`, and takes tenant/principal only from that verified host. It resolves the exact artifact/version pair in that owner scope and projects the exact P1 `media.operation-slice.inspect-artifact-version` result envelope. The authorized summary contains only `artifactId`, opaque `versionId`, `declaredMediaType` from the stored content type, and `declaredByteLength` from the stored size; omit `sourceRef` unless an authorized exact source reference is actually present. For a successful metadata observation, set both `integrityDisposition` and `lifecycleDisposition` to `UNKNOWN` unless a source record bound to that exact opaque artifact version supplies the corresponding recorded value. Extend the P1 typed lifecycle disposition enum with `UNKNOWN` to represent this explicit uncertainty. Do not infer either disposition from row existence, scan status, format-verification rows keyed only by artifact ID, digest equality, expiry, or successful upload registration. Omit unsupported verification references, digests, timestamps, and reason references. `observedAt` is the time of this exact owner read. Emit no bytes, `objectReference`, unrestricted metadata, rights/provenance references, or `scope` extension outside the P1 result schema.

For current-read denial return typed `ACCESS_DENIED`. Missing, stale, foreign-owner, cross-artifact, or mismatched exact-version tuples all return `NOT_FOUND_IN_CALLER_SCOPE` without revealing which identity check failed; absence is scoped and is not global nonexistence. Malformed or missing identity returns `INVALID_REQUEST`. A store/read failure returns `UNAVAILABLE` and no metadata. The command uses the one closed `--request-json` object with exactly `artifactId` and `artifactVersionId`; it rejects extra or trusted-context fields before dispatch. Bind this command to the existing J-02 `media.action.inspect-source` without expanding the J-02 journey's channel scope or claiming full CLI journey acceptance. Keep the canonical `/api/v1` routes, OpenAPI, legacy `artifact inspect`, and production CLI registry unchanged. Keep this command `NOT_ADMITTED` for production and the DEV_ONLY route/runtime outside production admission.

**Negative criteria:** Do not accept caller-supplied tenant/principal; substitute a latest alias; substitute SHA-256 for opaque version identity; pair identity or metadata from different records; expose content bytes or `objectReference`; turn metadata or `media:artifact:read` into source-use rights, availability, consent, retention, processing, render, or delivery authority; expose details distinguishing missing, stale, foreign, or mismatched scope; or promote the command to production.

**Limits:** PXD-276 binds one exact-version DEV_ONLY metadata query and local-development CLI command to existing P1/P3 intent. Integrity and lifecycle remain explicitly unknown until exact-version evidence exists. It does not modify canonical `/api/v1`, the production command registry, current rights semantics, upload state, PXD-232's route/SDK pair count, or J-02's end-to-end channel/admission status. Runtime verification is local engineering evidence only; independent PDP acceptance, owner acceptance, production admission, and release qualification remain open.

### PXD-277 — Define exact SceneGraph version inspection for storyboard context

**Authority:** Delegated Media technical product-owner decision under the user's explicit authorization for this narrow SceneGraph source decision and future appropriate tasks. This defines one exact-version, metadata-only SceneGraph observation; it is not independent PDP acceptance, current source-use rights, reviewer approval, rendering authority, runtime admission, or release authorization.

**Source basis:** PDP-0 `domain-model.yaml#SceneGraph` identifies a versioned visual representation containing visual entities, assets, transforms, materials, cameras, lights, and typed bindings, while leaving engine-specific objects adapter-private. PDP-1 already defines the exact SceneGraph identity tuple, the exact ScenePlan-to-ProjectRevision and ordered ScenePlan-to-SceneGraph bindings, the Timeline snapshot containment in ProjectRevision, ProjectRevision asset membership, and MediaAsset-to-exact-ArtifactVersion references. PXD-235 fixes authored list position as the ScenePlan-to-SceneGraph mapping and requires the exact Timeline snapshot in the exact immutable ProjectRevision. No authoritative SceneGraph store/read provider, source-rights join, or exact-version review-state source is currently established.

**Decision:** Define `media.operation-slice.inspect-storyboard-scene-graphs` as a read-only query over an exact ScenePlan edition, exact ProjectRevision, exact Timeline snapshot in that revision, and the unique ordered `sceneRefs` array. Resolve each graph only by `[tenantId, projectId, sceneGraphId, semanticVersion]`, preserve request array order exactly, and return only when each exact immutable version and its reference envelope can be established. Every `assetVersionRefs` entry pairs one exact `[tenantId, projectId, assetId]` MediaAsset with one exact `[tenantId, artifactId, versionId]` ArtifactVersion from the same persisted relation; each asset must be a member of the bound ProjectRevision and the artifact/version must equal that asset's exact `media.rel.asset-artifact-version` target. The requested Timeline snapshot must be an exact member of that same ProjectRevision. No SceneGraph is inferred from, or treated as a Timeline scene/clip.

The observation returns exact graph, ProjectRevision, Timeline, and asset/version identities plus the SHA-256 of the immutable serialized graph content as an integrity field only. It returns no content bytes, object reference, engine-specific payload, or public transform/coordinate/material/camera/light interpretation. On every observation, rights and review dispositions remain `UNKNOWN` unless a future source decision binds authoritative evidence to the exact referenced versions. `RESOLVED_EXACT` certifies only that the exact identity and snapshot/membership references were resolved for this observation; it never implies rights, review approval, renderability, or admission. Any UNKNOWN rights or review disposition blocks source processing, render, and admission.

Use the trusted host tenant and principal only; request selectors omit tenant and resolve canonical identities by adding the host tenant, while result identities include that tenant. Current project-read and exact artifact-metadata-read authority are checked on each call; caller payload cannot override trusted identity. Return `NOT_FOUND_IN_CALLER_SCOPE` for absent or non-visible identities without distinguishing global absence, `STALE` for an exact version or requested ProjectRevision/Timeline membership that no longer matches the current authorized snapshot, and `UNKNOWN` when the exact source record, membership, or integrity cannot be established. Rights and review fields remain `UNKNOWN` on an otherwise `RESOLVED_EXACT` metadata result because those authorities are not bound; they block source processing, render, and admission. Never substitute a newer graph, timeline, revision, asset, or artifact version.

For the existing arrange-scenes screen only, project this query through the loopback DEV_ONLY supporting route `POST /dev/v1/projects/{projectId}/storyboard-scene-graphs/resolve`, enabled only when `MEDIA_PROJECT_TIMELINE_DEV_ENABLED=true`. The body is the exact P1 request, tenant and principal remain host-derived, and the path project must match every exact request reference. Bind the passive read to P3 `media.view.arrange-scenes` on screen entry or explicit refresh when all exact refs are available. Keep the route outside canonical `/api/v1`, production route/OpenAPI manifests, and PXD-232's route/SDK pair count. This supporting query has no content-byte read, write, approval, render, delivery, or production effect.

**Negative criteria:** Do not use SHA-256 as graph/version identity or proof of currentness; sort scenes by time; infer ScenePlan membership from a graph ID; infer Timeline membership from similarly named scenes; treat ProjectRevision membership or artifact-read permission as source-use rights; infer review from metadata, presence, or a neighboring version; expose bytes or `objectReference`; return a partial successful list when any requested exact ref cannot be established; or promote `UNKNOWN`, stale, or not-found results to success.

**Limits:** This decision defines P1 exact-version read semantics plus one supporting DEV_ONLY route and passive P3 arrange-scenes read binding. The existing owner-approved save route remains distinct. SceneGraph runtime/storage parity, current source-rights evidence, authoritative review-state evidence, independent PDP-1/PDP-2/PDP-3 review, rendering, and runtime admission remain open. Canonical `/api/v1`, the production route manifest, task status, campaign denominator, and release status are unchanged.

### PXD-278 — Bind DEV_ONLY exact stream-session state observation

**Authority:** Delegated Media technical product-owner decision under the user's explicit authorization for this narrow stream-inspection binding. This is a passive local observation definition, not independent PDP acceptance, production admission, or release authorization.

**Source basis:** P1 `media.operation.stream-session.inspect.v1` already fixes the exact result, the six supported stream states, host-attested tenant/principal context, and the requirement for stored source state plus issuer evidence. The PostgreSQL `media_stream_sessions` row has a scoped primary key, a state, and a version incremented by supported store mutations; the existing `/api/v1` handler returns an open-ended `StreamSessionView` and does not provide the P1 observation envelope. The existing P2 `media.http.adapter.inspect-stream.v2` already names the separate `/api/v2/streams/{sessionId}` operation.

**Decision:** For one DEV_ONLY point-in-time inspection, designate the PostgreSQL stream-session store as the state issuer and the exact row snapshot returned by that store as the state evidence. The host must supply the authenticated tenant and principal. The storage lookup must apply `tenant_id`, `session_id`, and `principal_id` together in its SQL predicate before returning row data; absent and foreign-principal rows are the same `NOT_FOUND_IN_CALLER_SCOPE`. Do not implement this read as `find(tenant, session)` followed by an in-process principal filter.

Read `state`, positive `version`, and PostgreSQL `statement_timestamp()` in one SELECT statement. `observedAt` is that statement timestamp, not `updated_at`. `readVersion` is `postgresql-stream-session-row-v1:<decimal version>` and is scoped to the registered PostgreSQL state authority plus the host-attested tenant and requested session. It is a row revision: every supported successful row mutation increments it, including lease and frame updates that do not change state. It is not globally unique or a future-currentness token. `stateAuthorityRef` is the registered `media.authority.stream-session-store.postgresql.v1` reference. `stateEvidenceRef` is `media.evidence.stream-session-row.v1:<readVersion>`, scoped to the same trusted tenant/session and generated only by the store adapter. `OBSERVED` is returned only when the exact same row snapshot has one of the P1 registered state values and the scoped read receipt is complete. A row with a valid version and observation time but absent or unsupported state returns `observation.disposition=UNKNOWN` with that snapshot's `readVersion` and `observedAt`.

The evidence reference is an ephemeral read receipt for this passive DEV_ONLY response. It does not establish that the row remains current after the response, preserve the row after a later update, or support historical replay. Persisted read history is not required for this bounded observation; a future durable audit/replay requirement must define a separate append-only receipt before use. A fresh authorized observation is required before any subsequent decision or effect. The route requires a signed DEV_ONLY identity and loopback caller, returns no connection token or other session fields, and has no state effect. Existing `/api/v1/streams/{sessionId}` remains unchanged and is not promoted to the P1 result contract.

**Typed outcomes and negative criteria:** Missing identity/current scoped read authority is `ACCESS_DENIED` before row lookup; no row matching the exact tenant/session/principal tuple is `NOT_FOUND_IN_CALLER_SCOPE`; unsupported store, database failure, incoherent version/time, or incomplete receipt is `UNAVAILABLE` or `UNKNOWN_OBSERVATION`, never `OBSERVED`. Preserve P1 `UNKNOWN` for a readable row whose stored state is missing or unsupported. Do not expose a foreign row, infer state from lifecycle events, map the session creator as the issuer, infer lease validity or frame finality, return the broad legacy session record, or use a cached receipt to authorize a mutation.

**Limits:** PXD-278 binds one DEV_ONLY `/api/v2/streams/{sessionId}` passive read to the existing P1 operation and P3 J-29 step 01. It does not add CLI behavior, modify `/api/v1`, add production OpenAPI/route-manifest membership, change PXD-232's seven route/SDK pairs, create persisted history, admit runtime effects, or claim independent PDP acceptance or production qualification.

### PXD-279 — Define exact project-revision restore semantics

**Authority:** Delegated Media technical product-owner decision under the user's authorization to resolve appropriate source ambiguities. This decision updates the bounded PDP-0 meaning and PDP-1 request contract only. It is not independent PDP acceptance, route admission, owner-rights approval, production qualification, or release authorization.

**Source basis:** P0 `media.project.restore` preserves history, current access policy, and source lineage but explicitly leaves the historical target unspecified. P1 `media.domain.project-revision.timelineSnapshotBinding.restore` already defines restore as one successor ProjectRevision containing selected historical project content. The DEV_ONLY timeline engine accepts exact `projectId`, `expectedHeadRevisionId`, `targetRevisionId`, and `requestId`, performs head compare-and-set and exact replay, and creates a new revision whose parent is the previous head. P1 `media.operation.capability.media-project-restore` did not carry the target revision or expected head. PXD-075 remains a separate local-draft/selection action and has no committed domain operation.

**Decision:** Restore one exact committed target ProjectRevision for the same trusted tenant and project. In the P1 request, `input1` remains typed, non-operative user-intent context: it cannot replace or change the selected target and is excluded from the canonical effective-payload fingerprint. `input2.payload.artifactId` identifies the project and `input2.payload.versionId` identifies the exact target revision; `parameters.expectedHeadRevisionId` separately identifies the exact current-head precondition. The selected target must be committed and caller-visible in that project; no latest alias, digest-derived identity, cross-project target, or implicit revision is accepted. A target equal to the current head still creates a distinct successor with identical selected content.

On success, the owner creates one new immutable ProjectRevision containing the target content, with `parentRevisionId` equal to the expected prior head, and advances the project head only by atomic compare-and-set. The new revision identity is distinct from both target and prior head. Every existing revision remains unchanged and addressable. Current access policy and membership are checked at effect time and are never restored from historical content; preserving source references grants no source-use rights, consent, availability, or permission for later processing/render/delivery effects. Exact replay with the same trusted tenant, principal, operation, requestId, target, and expected head returns the same receipt; a changed target or expected head under the same key conflicts. A stale head or inaccessible/missing target fails without head mutation or global-existence disclosure. Unknown finality is reconciled with the same request identity before retry.

**PDP bindings and limits:** P0 `media.project.restore` now names the exact target, expected-head CAS, immutable successor, and history/policy boundaries. The existing P1 capability command is advanced to operation version 2 with the exact expected-head parameter and target mapping above; success returns the new project/revision identity plus a closed restore receipt containing `projectId`, `targetRevisionId`, `expectedHeadRevisionId`, `parentRevisionId`, and `newRevisionId`. P1 result bindings require the receipt and typed output to match the exact project/successor, require the parent to equal the expected head, and require the new revision to differ from both target and prior head. P2 has no current binding for the DEV_ONLY `POST /dev/v1/projects/{projectId}/restore` route, and P3 has no committed restore action or exact revision-history selection experience. Those remain unbound and NOT_ADMITTED. Do not use PXD-075 as authorization, add restore to J-01's creation journey, repurpose J-26's delete/retention journey, or change canonical `/api/v1`, production OpenAPI, or PXD-232 route/SDK counts. Define the exact revision-selection read and a focused restore journey before authoring P2/P3 consumer bindings. Runtime admission and `media.dev.project-timeline-engine` acceptance remain OPEN.

**Negative criteria:** Do not rewind/delete history, mutate or reuse an existing revision identity, silently rebase a stale expected head, substitute another revision, disclose global target existence, restore historical membership/policy/rights, infer source-use authority from preserved lineage, claim that a transport response alone proves durable finality, or present a local draft undo as committed restore.

### PXD-280 — Define session-local project revision restore in J-18

**Authority:** Delegated Media technical product-owner decision under the user's authorization for appropriate follow-on source decisions. This defines a bounded DEV_ONLY supporting read/command and a J-18 session-history branch. It is not independent PDP acceptance, source-rights approval, production transport parity, runtime admission, or release authorization.

**Source basis:** P2 `media-editing-grammar.yaml` already bounds Undo/Redo to exact immutable project revisions observed in the current workspace session, exact target re-read and scope validation, CAS restore as a new successor, and exact head readback. The DEV_ONLY client has `GET /dev/v1/projects/{projectId}/revisions/{revisionId}` and `POST /dev/v1/projects/{projectId}/restore`. No history-list query or P1 arbitrary historical-revision query exists. PXD-075's `media.action.undo-or-redo-versioned-change` and the J-18 edit step remain local-draft eligibility only.

**Decision:** Define a separate committed action `media.action.restore-observed-project-revision`, available only for a previously server-observed immutable revision retained in the same active workspace session. The exact revision GET is a supporting read by both opaque `projectId` and `revisionId`; it rechecks current caller scope and returns only that exact revision. It does not enumerate history, infer global absence, or authorize source use. An optional J-18 recovery branch may invoke restore after output inspection without changing the terminal `finished-asset` outcome. The action remains distinct from PXD-075; every restore creates an immutable successor, and no render, export, review, rights, or delivery effect is reversed.

**P2 transport boundary:** Bind GET revision-by-ID and POST restore only under `ownerDefinedDevelopmentOnlyApiCandidate.excludedSupportingRoutes`. The GET uses path-only exact IDs, authenticated host tenant/principal, and current project-read authority. The POST uses path `projectId` plus exact `targetRevisionId`, `expectedHeadRevisionId`, and stable `requestId`, with current project-write authority; no caller identity fields are accepted. The DEV_ONLY request/response remains distinct from the P1 wire envelope: P1 typed intent and versioned-project provenance are not serialized, and `{revision,scope}` is not a P1 `restoreReceipt`. HTTP 201 alone is not success. The client must verify target identity/snapshot before dispatch, then re-read current head and confirm same project, exact new revision, parent equal to expected head, new revision distinct from target and prior head, and content equal to the selected snapshot. Any uncertainty remains UNKNOWN and reconciles the same request identity.

**Limits:** Keep both routes out of canonical `/api/v1`, production OpenAPI, route manifest, and PXD-232's seven route/SDK pairs. Keep runtime `NOT_ADMITTED` and journey acceptance `OPEN`. Do not add a general revision-history list, use PXD-075 for committed restore, claim source rights from revision metadata, treat the DEV response as the canonical P1 result, or change task denominator. Current Shared authority, owner acceptance, independent review, and production qualification remain separate gates.

### PXD-281 — Map three new actions to bounded effect/finality candidates

**Authority:** Delegated Media technical product-owner decision under the user's authorization for appropriate follow-on source decisions. This decision maps only the three named actions into the existing public effect/finality taxonomy candidate; it is not independent PDP-3 acceptance, public package publication, runtime admission, or release authorization.

**Source basis:** PXD-078 remains scoped to its original 144-action taxonomy cohort. The current action source adds `media.action.select-project-source-version` (PXD-272), `media.action.run-dev-only-simulation` (PXD-273), and `media.action.restore-observed-project-revision` (PXD-280), each with an exact typed action and P1 operation. Their current public taxonomy source has no records for those three action IDs, so the existing experience-specification projection rejects its complete action inventory.

**Decision:** Add exactly one owner-reviewed taxonomy candidate for each named action. Use the `external-call` taxonomy boundary for each exact owner operation reference, including the bounded metadata QUERY; this classifies the interaction boundary and does not imply domain mutation or successful execution. Copy each action's typed `reversibilityDisposition` and `confirmationDisposition`, and use the reversibility disposition as `undoabilityDisposition`. The source-version selector remains a bounded metadata observation with no source-use-rights claim; the DEV_ONLY simulation remains a model-output creation with no scientific, project, job, or provider finality; and observed-revision restore remains a confirmation-required immutable successor with no P1 receipt inference. Keep each record `OWNER_DEFINITION_CANDIDATE_PENDING_REVIEW` and `NOT_ADMITTED`.

**Negative criteria:** Do not add these actions to PXD-078's 144-action cohort or change that decision. Do not infer source rights, consent, availability, scientific validity, domain mutation, successful execution, output completeness, receipt finality, production support, public acceptance, or runtime admission from a taxonomy candidate. Do not extend this mapping to any other action or modify canonical `/api/v1`, production OpenAPI, route manifests, PXD-232's seven route/SDK pairs, or task denominators.

**Limits:** This source increment is restricted to the three taxonomy records and their exact validation/projection support. Generated candidates remain observations, not accepted PDP-3 definitions. Independent review, current authority, source-use rights, runtime admission, package publication, and release gates remain open.

### PXD-283 — Define owner-authorized J-20 recovered-result reconciliation

**Authority:** Delegated Media technical product-owner decision under the user's explicit authorization for appropriate follow-up tasks. This defines one additive PDP-0 capability for J-20; it is not independent PDP acceptance, source-rights approval, provider qualification, runtime admission, or release authorization.

**Source basis:** P0 `media.intent.resolve-job` and J-20 already require safe reconciliation without blind resubmission. P0 `media.job.check-outcome` remains a read-only evidence classification: its caller supplies stable attempt/evidence references and it returns a classified outcome without package registration. PXD-269 permits recovered success only after current identity, source rights, provider finality, exact package registration, and readback agree, and keeps the result UNKNOWN/private otherwise; it explicitly leaves the positive action open. PXD-282 defines the request-bound command boundary but needs a distinct P0 capability and current reconciliation authority.

**Decision:** Add the distinct PDP-0 capability `media.job.reconcile-outcome` under the existing `media.intent.resolve-job`, existing `MEDIA-REQ-CAP-JOB`, and J-20. It applies only to one existing tenant-scoped `OUTCOME_UNKNOWN` job with exactly one persisted recovered attempt and an already-produced output. The caller supplies the stable job reference, a stable reconciliation request ID, and the expected current job version; tenant and principal come only from fresh authenticated host context. The caller cannot select or assert an attempt, provider receipt, source version, rights decision, output, manifest, or package. The host must resolve and verify the exact original accepted request snapshot and its immutable submission fingerprint; without the exact snapshot/fingerprint binding, reconciliation is UNKNOWN and has no effect. It must also resolve fresh current `media:job:reconcile` authority for this job and package-finalization purpose, current source-use rights for the exact persisted source artifact version, authoritative finality for the exact persisted provider attempt, and the current job/attempt fence before registration and commit.

On success, register only the exact already-produced output for that attempt, preserve its complete manifest and source lineage, and report a completed job/package only after exact terminal readback. This is a canonical Media state change, not a query: matching tenant/principal/job/request replay returns the same committed result; a changed expected version or host-resolved attempt under the same request identity conflicts. If any identity, authority, original request snapshot/fingerprint, provider receipt, rights evidence, fence, output/manifest, registration receipt, or readback is absent, stale, denied, contradictory, mismatched, or unavailable, preserve `OUTCOME_UNKNOWN` and the private provider output; do not register or expose a package, emit completion, create an attempt, or redispatch provider work. Retry remains separate and requires authoritative classification. Keep P0 `media.job.check-outcome` unchanged.

**Negative criteria:** Never use the persisted submitter as current identity or treat a job/request ID, receipt, digest, old policy decision, or previous permission as current authority. Never reconstruct the accepted request from mutable or caller-supplied fields when its exact snapshot/fingerprint is unavailable. Never permit caller-selected attempt/source/output data, blind package registration, duplicate provider work, new attempts, inferred completion, or an UNKNOWN-to-COMPLETED transition without exact terminal readback.

**Limits:** The new capability is a source-only PDP-0 successor and is counted separately: current P0 source definitions total 470, while the historical 462-leaf denominator, PXD-226's immutable 463/469 population snapshot, and the seven PXD-207 applicability rows remain unchanged. It does not change canonical `/api/v1` or production runtime admission. Its definition does not provide current identity, permission, source-rights, or provider evidence; establish owner acceptance or independent review; qualify a provider; close J-20; or authorize any runtime route. The existing PXD-269 fail-closed branch remains authoritative whenever required evidence is unavailable.

### PXD-284 — Bind durable J-20 reconciliation identity, authority, and fencing

**Authority:** Delegated Media technical product-owner decision under the user's explicit authorization for appropriate follow-up tasks. This is a narrow PDP-1 successor to PXD-282 implementing the source contract for P0 `media.job.reconcile-outcome`; it does not provide independent review, runtime admission, provider qualification, source-rights approval, or release authorization.

**Source basis:** P0 PXD-283 defines the exact additive reconciliation capability and requires the immutable original accepted request snapshot/fingerprint, fresh `media:job:reconcile` authority, current rights and provider finality, and a current fence. P1 PXD-282 already bounds the command to `{jobId, requestId, expectedJobVersion}` and the existing T04/T05 transitions, but its request ID does not distinguish reconciliation idempotency from the original submit identity, it lacks a durable typed reconciliation receipt/storage shape, and it does not fully bind the fence to T04 and the package-registration/T05 finalization boundary.

**Decision:** Bind `media.operation-slice.reconcile-job-outcome` to P0 capability `media.job.reconcile-outcome`. Keep the wire request exactly `{jobId, requestId, expectedJobVersion}`; host-attested tenant/principal are context, and `requestId` identifies this reconciliation command, distinct from the immutable original submit request ID held by the accepted job snapshot. The host resolves the exact immutable accepted request snapshot and verifies that its original submit request ID and submission fingerprint match the immutable job acceptance record. The snapshot establishes original intent and source lineage only; its saved identity, rights, policy, consent, or authority values are historical and cannot satisfy current authorization.

Bind exact current `media:job:reconcile` permission to the authenticated tenant, principal, job, operation, and recovered-output package-finalization purpose. This permission is distinct from cancellation and cannot be inferred from roles, submitter identity, prior decisions, or cancellation authority. Persist a reconciliation request fingerprint and durable typed result receipt separately from the original job submission fingerprint/receipt. Exact same-key and same-fingerprint replay returns the same receipt; changed request bindings conflict without effect. UNKNOWN is resumable only for the same command identity, exact accepted snapshot, exact persisted attempt, and still-current fence; no attempt or provider dispatch is created.

The Media job owner claims a host-generated monotonic fence epoch atomically with T04's expected-version compare-and-set, bound to the reconciliation request/fingerprint, original snapshot/submission fingerprint, and exact attempt. The same current fence and bound tuple are revalidated in one atomic finalization transaction that inserts exact package metadata, commits only T05 `RECONCILING → COMPLETED`, persists the final receipt, reads back and verifies the exact terminal job/attempt/package tuple before commit, and exposes package visibility. Provider bytes remain private before that transaction. A lost commit acknowledgement is resolved only by replaying the same command identity and reading the durable receipt. If the job and canonical package metadata cannot share that atomic boundary, the route remains NOT_ADMITTED and the registration effect does not run. Missing, stale, denied, contradictory, superseded, or unavailable evidence aborts finalization: retain UNKNOWN classification and private output, with no package registration, completed event, new attempt, or dispatch.

**Negative criteria:** Do not add caller-supplied tenant, principal, attempt, fence, rights, policy, provider, receipt, output, or manifest fields. Do not conflate command `requestId` with the original submit request ID or overwrite original submission evidence. Do not accept stale snapshot authority as current, map cancellation permission to reconciliation, split package registration from T05 finality, or return success without exact terminal readback.

**Limits:** This P1 source increment leaves P0/P2/P3 definitions outside its write scope, leaves the declared campaign denominator and PXD-078 cohort unchanged, and does not change canonical `/api/v1`. Keep DEV_ONLY transport/runtime `NOT_ADMITTED` and independent review open. The source schema is logical only; it does not assert a physical receipt table, shared transaction implementation, current identity/policy/right/provider adapters, provider qualification, owner acceptance, or J-20 closure. If exact receipt persistence or the shared atomic finalization boundary cannot be proven, preserve private UNKNOWN and do not admit the runtime route.

### PXD-285 — Bind the J-20 recovered-outcome action and experience

**Authority:** Delegated Media technical product-owner decision under the user's authorization for appropriate follow-on source tasks. This is a narrow P3 binding to the P0 capability and P1 v2 command already defined by PXD-283/PXD-284. Independent review remains open; runtime remains `NOT_ADMITTED`.

**Decision:** Add the distinct `media.action.reconcile-job-outcome` and J-20 step 8 on the existing `media.view.job-status` experience. Bind it to P1 `media.operation-slice.reconcile-job-outcome` contractVersion 2, with the exact closed request `{jobId, requestId, expectedJobVersion}`. Here `requestId` identifies this reconciliation command and is distinct from the original submission request ID. Tenant, principal, exact accepted request snapshot/fingerprint, existing attempt, current rights, provider finality, and monotonic fence are host-resolved and rechecked. The P2 `actionIntents` projection supplies availability only and cannot authorize the effect.

P3 maps the action to the already-defined DEV_ONLY `POST /dev/v1/jobs/{jobId}/reconcile-outcome` route and the separate `job reconcile-recovered-outcome --request-json` CLI command. The read-only `job reconcile` command remains unchanged. PASS requires T04 fence claim followed by atomic T05 `RECONCILING → COMPLETED`, exact package metadata registration, durable typed receipt, and exact terminal readback. DENIED has no effect. UNKNOWN keeps output private and unregistered; only the same command request/fingerprint may resume or return the identical receipt. Never dispatch provider work or create an attempt.

**Limits:** Keep canonical `/api/v1`, PXD-232's seven route/SDK pairs, PXD-078's 144-action cohort, and PXD-281's three-action scope unchanged. This adds one P3 action and one J-20 step only; the 30-journey count is unchanged. The action and journey remain definition-only pending independent review, and the DEV_ONLY/runtime route remains `NOT_ADMITTED`.

### PXD-286 — Bind the DEV_ONLY J-02 exact upload-version handoff

**Authority:** Delegated Media technical product-owner decision under the user's explicit authorization for this and appropriate follow-on source tasks. This binds one DEV_ONLY response projection to the existing J-02 completion operation; it is not independent PDP acceptance, source-rights approval, runtime admission, or release authorization.

**Source basis:** P1 `media.operation-slice.complete-upload` already defines an owner result containing `artifactId` and opaque `versionId` only after owner-confirmed artifact registration, and its replay semantics preserve the original artifact identity. The canonical completion wire response is `MediaArtifact`, which intentionally omits `versionId`. J-02 step 5 requires the exact `(artifactId, versionId)` pair, and PXD-276's exact metadata read cannot discover a missing version ID. The current persisted completion path stores the upload-to-artifact association and opaque artifact version together; it does not derive version identity from SHA-256.

**Decision:** For only the J-02 DEV_ONLY source-free upload flow, bind `POST /dev/v1/artifacts/uploads/{uploadId}/completion` as a projection of the existing P1 `complete-upload` operation's owner result. This is the same command, including its ordinary first-call finalization effect; it reuses the exact upload ID and current P1 completion/replay behavior, so a lost response or launcher restart can reconcile the same completed upload and recover its original owner-issued `(artifactId, versionId)` tuple. Tenant and principal come only from verified DEV_ONLY host identity. Require current `media:artifact:write` to invoke completion and current `media:artifact:read` before revealing the exact tuple. The request is bodyless and accepts no caller identity, version, digest, or latest selector. Return only the P1 `artifact-version-reference-only-after-owner-confirmed-registration` output with its required `artifactId` and opaque `versionId`; preserve `REJECTED` or `UNKNOWN_OUTCOME` without an artifact output. The tuple may feed PXD-276's existing exact-version metadata read. SHA-256 remains a separate content-integrity value and is not an artifact version identifier.

**PDP bindings:** Reuse the existing P0 J-02 development-only upload profile, P1 `complete-upload` operation and owner result schema, P2 DEV_ONLY transport composition, and P3 J-02 completion-to-inspection flow. Add no P1 operation, action, journey, journey channel, or PXD-232 route/SDK pair. Keep the supporting route outside PXD-232's seven canonical route/SDK pairs. The canonical `/api/v1` completion route and `MediaArtifact` response remain unchanged. A successful owner tuple proves only exact artifact-version identity; it does not prove availability, source rights, consent, processing permission, production storage admission, or full J-02 acceptance. Keep runtime `NOT_ADMITTED` and J-02 `OPEN`.

**Negative criteria:** Do not expose a tuple before owner-confirmed registration; accept caller-supplied tenant/principal/version/digest; infer a version from SHA-256; select or substitute latest; reconcile a different upload after uncertainty; disclose bytes or `objectReference`; treat read permission or metadata as source-use authority; or change canonical `/api/v1` schemas.

**Limits:** This decision binds only the existing DEV_ONLY J-02 completion-result handoff and the already-defined exact-version inspection that consumes it. It does not create a new owner operation, change P1 identity semantics, admit host/runtime behavior, establish rights or consent, refresh the current Docker-backed restart receipt, close J-02, or authorize production release.

### PXD-287 — Bind exact-version review comments as an optional DEV_ONLY screen action

**Authority:** Delegated Media technical product-owner decision under the user's explicit authorization for appropriate follow-on source tasks. This is a narrow P1/P2/P3 definition correction; it is not independent PDP acceptance, reviewer-role certification, human approval, runtime admission, or release authorization.

**Source basis:** P0 `media.project.review` and J-21 already require an exact immutable artifact version, current reviewer scope, and comments anchored to that version. P1 `media.operation.action.record-review-comment` already defines an append-only comment whose receipt does not establish approval, but its request omits the numeric review-case CAS used by `AppendRequest` and its result omits the returned case revision and currentness. The DEV_ONLY `POST /dev/v1/reviews/{caseId}/comments` route resolves an owner-issued case in verified tenant/principal scope, accepts `expectedCaseRevision` plus comment fields, rechecks current owner or assigned-reviewer authority, and returns a flattened append view. Its current response is not the closed P1 owner-receipt envelope, so it cannot be represented as an admitted transport mapping.

**Decision:** Reuse the existing P0 capability and exact-version semantics; do not add a capability, requirement, journey, or denominator row. Add `expectedCaseRevision` as a nonnegative integer compare-and-set field to the P1 comment request, independent of the opaque artifact version ID. For the exact-output comment operation, P1 `exactTarget`, `expectedParentOrRevision`, and `reviewSubjectRef` preserve the same full typed canonical ArtifactVersionRef; the owner-issued review case supplies those references under trusted context. Add the resulting `caseRevision` and exact-subject `currentness` to the P1 append-receipt definition. Preserve tenant/principal-scoped `requestId` replay and require the same request fingerprint on UNKNOWN recovery.

At P2, define only the loopback DEV_ONLY candidate `POST /dev/v1/reviews/{caseId}/comments`. Its raw body remains the current closed shape `{requestId, expectedCaseRevision, text, disposition, annotation?}`; the case ID comes from the path and is resolved under the verified host tenant/principal. This J-21 binding covers ARTIFACT_VERSION cases only; the current handler also accepts PROJECT_REVISION cases, so a future admitted adapter must enforce the artifact-only scope. The UI may treat an explicit Record Comment POST as client intent only after displaying the exact ArtifactVersionRef and append effect; the handler does not verify UI provenance and currently supplies `confirmed=true` internally. Require the DEV host to bind loopback (the route itself does not enforce this), plus current project-write and artifact-read permissions; the owner or an active, unexpired assigned reviewer must be authorized at the effect boundary. A future adapter may map P1 `payload.commentText` once to runtime `text`, require the duplicate `reviewPayload.commentText` to match exactly, and map `reviewPayload.disposition`. P1 `payload.anchorRef` has no route field or source-backed mapping to the case subject or runtime annotation; P1 `payload.category` has no route field; and raw-route `annotation` has no P1 source. Do not drop or infer these values, so request parity remains `NOT_EQUIVALENT` until explicit mappings are defined. The current flattened response fields (`appendRecordId`, `caseRevision`, `currentness`, `establishesApproval=false`, and replay/time identity) are source evidence, not the closed P1 result envelope; an adapter and real transport verification remain required before operation admission.

At P3, bind `media.action.record-review-comment` on the existing exact-version review screen as an optional action associated with J-21, not a required completion step. It targets only the exact immutable ArtifactVersionRef of the owner-issued review case, uses case-revision CAS, and returns append-only evidence. Keep the approval mutation blocked, approval observation read-only, J-21 completion conditional on separate current `HUMAN_REVIEW_APPROVAL`, and runtime `NOT_ADMITTED`. The canonical `/api/v1` surface, production manifest, and PXD-232's seven route/SDK pairs remain unchanged.

**Negative criteria:** Do not treat a project/artifact read permission or reviewer assignment as source-use rights, human approval, or delivery authority. Do not infer `expectedCaseRevision` from an artifact version ID, use `latest`, retarget comments to a newer artifact version, submit another write while an earlier outcome is UNKNOWN, or claim the flattened route response is the P1 owner receipt. Do not admit approval/rejection decisions through the comment action.

**Limits:** This decision corrects the P1 case-revision and exact-subject identity contracts and defines a DEV_ONLY route candidate plus an optional screen action. It does not change P0 meaning, add an ordered journey step, certify human reviewer authority, prove shared project-head/review CAS, enforce client confirmation or loopback binding in the current handler, restrict the current route to artifact cases, resolve P1 category/anchor versus route annotation request parity, adapt the flattened response to the P1 owner-receipt envelope, admit route/runtime behavior, close J-21, or authorize production release. `media.dev.versioned-review-and-approval` remains OPEN.

### PXD-288 — Bind final recorder rendering to the existing governed render-job operation

**Authority:** Delegated Media technical product-definition decision under the user's instruction to resolve blockers and continue development, 2026-12-01. This selects the recorder-to-render semantic binding; it is not independent review, a human rights grant, production admission, or a completed implementation.

**Source basis:** `media.operation.action.submit-render` in PDP-1 operations.yaml, the async-job-command profile, the existing J-13 render-output contract (which remains J-13-specific), `FinalRenderRequest`, `validateAndSnapshotRenderRequest`, `stableRenderIdentity` and `publishFinalRender` in the recorder SDK, existing production rendering owners, and MediaDevRequestLedger/MediaRequestLedgerContracts. At reviewed main 6665fad638c8e55916160c3289caf1c7632e26b6, the SDK calls muxAndVerify before creating its upload session; upload idempotency alone does not fence rendering.

**Decision — exact mapping:** The recorder final-render intent is a specialization of the existing submit-render operation, not a second public operation or a reinterpretation of recording.integrate. Preserve submit-render v1's closed request envelope and require all of its declared fields. The client must retain one stable caller requestId for one explicit render intent; the validated existing renderId may serve as this ID only when it is explicitly bound one-to-one in the tenant/principal/render lane, satisfies the actual ledger/operation identifier contract, and is persisted/reused. No random ID regenerated on replay, no implicit hash-as-request-ID, no deriving authority from renderId.

- exactTargetRefs: the owner-resolved immutable resolved-plan reference/version for the recorder execution; use only the existing allowed domain object references. The resolved-plan owner binds the ordered executed scene runs and exact capture/narration/caption/credit versions, rational clock/timebase, duration, output policy and explicit render profile. Scene IDs, lineage strings and arbitrary filenames are not substitutes for plan/target refs. If this plan is not yet durably resolvable, implement the existing resolved-plan owner binding before dispatch, not a second target store.
- admittedOperationRef: exactly media.operation.action.submit-render; explicitConfirmation: existing source-defined confirmation for this exact actor/target/effect and immutable input fingerprint, obtained through the authorized host action. No auto-confirmation, fixture approval or fabricated confirmation.
- sourceSnapshot: host-issued snapshotId and canonical sha256-prefixed digest of the immutable ordered source-version manifest, including exact artifactVersionRefs and source lineage; distinguish opaque artifact version identity from content SHA-256. Include projectBacked and exact projectRevisionRef when project-backed; never silently resolve current/latest or treat a project-free scenario as project-backed. Require durable exact source versions for captured frames/media and every used narration/caption/credit asset; caller labels and in-memory bytes alone are insufficient. Use existing snapshot canonicalization; if undefined, specify one deterministic length-delimited or canonical structured encoding in its owning schema and share golden vectors.
- renderProfileRef: explicit owner-resolved immutable supported profile, containing or binding codec/container, frame rate and CFR/VFR choice, timebase/duration, audio and caption/credit treatment, bounded output size and output-slot semantics. Persist exact profile version in the job's resolved plan/result. Do not guess a profile from file extension or silently coerce VFR to CFR. Existing FinalRenderRequest metadata (fileName, classification, retention) belongs to the resolved output plan/authorized artifact policy, not extra fields in the closed submit-render request. destinationOptions defaults to [] for recorder artifact creation; delivery is a separate authorized effect.
- tenantId/principalId/workspace and current source rights/consent/purpose are trusted host resolutions, never caller assertions. Resolve and recheck at claim/admission, before mux/registration and disclosure/replay. Persist exact decision references as provenance, but evaluate current authority separately.

**Decision — durable execution and finality:** The canonical async job/attempt authority owns admission, exclusive pre-mux claim, fence, dispatch uncertainty, artifact association and terminal readback. Reuse the existing PostgreSQL request ledger and canonical job/artifact/outbox mechanisms as applicable; do not create an independent client claim ledger or allow two execution owners. The existing generic MediaDevRequestLedger.run implementation may reclaim a dead owner's lease and invoke produce, release on exception, return a result after a superseded fence, and prune terminal rows. Do not use this unchanged for a recorder effect whose outcome may be unknown. Adapt the existing owner path to persist intent and claim before mux, reserve stable per-output identity, record effect-start/UNKNOWN before effect, and on takeover reconcile persisted output/upload/registration receipts before any new production. A stale fence cannot return success or publish; a thrown exception or expired lease alone is not proof that nothing happened. Resume exact acknowledged upload bytes if provable; otherwise reconcile. Retry only when prior effect is proven absent and the existing retry-job authority admits a new fenced attempt. Preserve request-to-output identity/tombstone for the required replay/retention horizon; erasure never triggers regeneration. No blind retry after ambiguous effect.

The submit-render response remains admission-only: requestId, logicalJobId, sourceSnapshotDigest, renderProfileRef, durableAdmissionReceipt. It is not a completed render or delivery. The recorder's owner-resolved plan/profile explicitly declares one required final playable recording slot for this initial supported profile, with no partial-success permission. The existing general job/result owner must bind request fingerprint, job/revision, exact source snapshot/version, resolved plan/profile versions, slot, artifact opaque version and checksum, registration receipt, probe/decoder findings and current authorized readback. Reuse the J-13 exact-output-set principle without requiring J-13-specific rig/scene identities for a non-J-13 recorder request or broadening its source contract. COMPLETED/PUBLISHED requires the exact required slot and durable authoritative readback; an HTTP response, codec return, upload session, uncommitted bytes or missing receipt is not finality. Unknown and reconciling remain distinct, and cancellation after possible effect does not establish failure. The SDK maps PUBLISHED only from this validated terminal observation; partial upload is not publication. Actual delivery remains separate.

**Implementation binding:** Update the existing owning PDP-1/PDP-2/PDP-3 records for this exact specialization as needed (no new operation identity, no blanket runtime admission); then wire the recorder SDK and existing launcher/render runtime/production rendering and PostgreSQL job/ledger/artifact paths. Preserve the current public ABI via a compatible adapter or explicitly migrated consumer contract; the legacy unbound effect path stays fail-closed. Use the existing probe checks and real pinned FFmpeg/ffprobe, not a mock output. Complete one hosted consumer recording with authorized owned inputs including narration, timed captions and credits, decode/probe/byte readback, same-ID replay, conflicting fingerprint, parallel duplicate, denial/revocation, cancellation, crash before mux, crash after effect before receipt, lost upload/completion acknowledgement, stale fence and erasure. Prefer a real isolated DEV_ONLY host for engineering; genuine workspace/source rights and independent acceptance remain distinct. No extra audit/evidence campaign.

**Limits:** This resolves the missing technical mapping decision. The existing source contracts, route/channel/runtime admission, actual owner authority, implementation and acceptance must still be reconciled and tested. No external identity, model/codec license, legal consent, human signature, qualified host, provider effect, delivery, release or task verification is asserted. Keep media.dev.recorder-mux-and-final-artifact OPEN until original acceptance passes.

### PXD-289 — Bind recorder capture and caption source receipts

The recorder completion plan delegates these two internal producer bindings to Media’s PDP-1 definitions. Independent review and runtime admission remain open.

Reuse the existing capture-attempt, caption-version, and Media artifact owners. The capture owner exposes a recorder source only after verifying authorized attempt completion, the exact source-to-encoded clock mapping, and the durable registration of exact encoded bytes. A stop acknowledgment alone establishes no playable output. For a canonical caption version, the artifact owner registers deterministic WebVTT only for a supported source-clock map with exact whole-millisecond cue boundaries. This preserves caption identity and leaves exact clip-to-STORY placement with the existing resolved-plan owner.

The source records are `recorder-studio-contracts.yaml#objects/@id=media.recorder.capture-source/finalizationBinding` and `domain-objects.yaml#objects/@id=media.domain.caption-version/recorderWebVttSourceBinding`. PXD-288 remains the authority for consuming registered versions in final rendering.

Refuse alias versions, stale or foreign authority, unavailable or unsupported clock mappings, stop-only or upload-only evidence, contradictory registration receipts, and replay with changed immutable inputs. Reconcile an uncertain registration against its original identity before any new effect. Caption registration, caption comparison, and render plan resolution do not publish a source artifact as a side effect.

Project the producer receipts where the existing recorder host consumes exact capture and caption sources. Bind any user-exposed materialization action through PDP-2 and PDP-3 before runtime admission. Narrative assets, credits, and explicit render confirmation remain separate owning inputs.


### PXD-290 — Bind project-backed output reviews to the producing revision

**Authority.** Delegated Media technical definition decision for J-21. Independent definition review, runtime admission and authentic human approval remain open.

For the existing exact-output review decision, resolve the selected registered ArtifactVersion through its owner-confirmed RenderOutcome, producing job and accepted immutable plan. Use the plan owner’s exact project revision when that plan has a defined project-backed binding. PXD-288 supplies one such binding. The immutable producing revision is the expected head. Use the canonical project head as the compare owner and serialize that check with the review-case compare, append and replay receipt. The operation leaves the project head untouched. Missing or contradictory lineage or an unavailable atomic boundary leaves the operation UNKNOWN. A confirmed newer head prevents a fresh append for the superseded revision.

Reconcile a retry under the original trusted tenant, principal, request and fingerprint. With current disclosure authority, replay returns the original committed receipt and observes currentness against the same producing revision. An advanced head makes that evidence historical and stale. No new append or retarget occurs. A changed fingerprint conflicts. Never infer the producing project from artifact use, caller lineage, preview metadata or the current head.

The producer and the reviewer have separate authority. The RenderOutcome, job and plan owners resolve lineage within the trusted tenant. The operation passes the producing tuple only to its internal head comparison. The existing current authority decision must bind the authenticated reviewer, exact case, declared review scope, output version and producing revision. Recheck that authority before append and before receipt disclosure. A producing principal’s historical source-use authorization, a review assignment or verified identity alone cannot supply this decision. Missing exact reviewer authority leaves the operation UNKNOWN.

The existing PDP-1 review operation owns the binding. The related J-21 PDP-3 action references it. No wire fields, route, ordered step, approval transition or delivery effect are added. J-21 still requires a separate current HUMAN_REVIEW_APPROVAL observation for the same registered output.


### PXD-291 — Draft the private J-20 FLAC transcode profile and destination

**Authority.** Delegated Media technical proposal for the existing J-20 transcode submission boundary. Profile and destination owner approval, provider qualification and runtime admission remain open.

The real DEV recovery fixture encodes an exact WAV source as FLAC at 8 kHz mono. It checks full decode, stream format, output digest, source digest and recovery. Use it to define one candidate typed profile and one candidate destination in the existing PDP-1 acceptance boundary. Require the explicit profile identity and version, one authorized immutable WAV source, and an exact private Media artifact registration destination. Resolve storage through the existing Media owner, then verify the encoded stream and digest before immutable registration. Preserve the existing fenced T05 commit and terminal readback rules. The candidate supplies no external publication or delivery acknowledgement.

Reject defaults, mismatched profile references, other source kinds, aliases, caller-selected storage or external locations, incorrect encoded bytes, and unavailable authority. Existing P0 scope and P2 transport remain as defined. Fixture evidence does not certify this candidate profile or provider, authorize a destination, or admit the canonical submit operation.


### PXD-292 — Reserve the first typed transcode attempt before worker activation

**Authority.** Delegated Media technical definition for the existing J-20 typed transcode submission path. It does not admit the runtime, select a provider or approve a profile or destination.

Persist the first canonical JobAttempt, stable dispatch intent identity, and owner-allocated execution fence with the job and exact acceptance snapshot. Include the request fingerprint, exact sources, profile configuration digest, budget and acceptance authority references. A durable reservation has no worker lease and must be complete before the job can be reported QUEUED. Use one canonical attempt identity grounded in the V016 attempt key. The V011 legacy intent is outside this binding.

Activation compares the existing reservation and exact job version after fresh authority checks. It claims a worker lease and a newer execution fence on the same attempt and moves the job to RUNNING. Write EFFECT_STARTED under that lease and fence before any provider call. Exact acceptance replay keeps the original job, attempt and intent. Neither receipt establishes provider acceptance or finality.

Restart preserves a complete, unactivated reservation. An expired claim can be replaced on the same attempt only after durable proof that the effect marker was never committed and fresh authority checks. When a prior effect is possible, retain OUTCOME_UNKNOWN and reconcile the same attempt without automatic redispatch. This changes neither legacy submission behavior nor the T04/T05 reconciliation fence.


### PXD-293 — Define the least-privilege Media workspace return mapping

**Authority.** User-delegated Media product-definition ownership. This decision supplies Media's request values only; Shared continues to own membership, allowlisting, authentication, and authorization.

For J-01's authenticated workspace selection, resolve the Media-registered return route `media.return.first-use.project-list.v1` to the existing `media.view.find-projects` destination and request only `media.operation-slice.list-projects.v1`, bound to `media.operation-slice.list-projects` contract version 1. The host constructs both values from this fixed mapping after the user selects the exact workspace. It never accepts a return URL, path, scope list, or route mapping from the caller. Media consumes only this requested scope even if Shared reports additional granted scopes; the project-list operation still performs its own current tenant, principal, workspace, and project-read checks.

Use `PUT /api/v1/workspace-context` as the Media host adapter for the existing `media.action.select-identity-confirmed-workspace` external Shared handoff; it adds no Media domain operation or domain mutation. Its closed JSON body is exactly `{workspaceId}`. Derive principal and tenant only from a verified OIDC bearer, require `X-Tenant-Id` to match that verified tenant, and reject any caller-supplied identity, scope, return target, route, URL, or credential field. The host creates, completes, and reads back the Shared continuation with a fresh host-generated request ID and nonce, the fixed return target above, and the sole requested scope above. It correlates the exact original workspace selection with the continuation and verified principal/tenant and requires a fresh current `ALLOWED` result with the exact requested scope before updating local context.

After that exact `ALLOWED` readback, persist only the latest exact `workspaceId` preference in Media's existing PostgreSQL authority, keyed by verified `(tenantId, principalId)`. This preference is durable across process restart but is not membership, authorization, or a cached policy decision. The preference stores no bearer, nonce, continuation or receipt identifier, membership revision, or scope. One row exists per key; each later confirmed selection atomically replaces the prior workspace, with the last confirmed write winning. A denied, stale, mismatched, unknown, unavailable, or unpersisted selection never overwrites the prior row; the host returns no selection success. The Shared response has no workspace ID and must never supply the stored value. Only after the persisted selection succeeds may the host return `204 No Content` and navigate to the find-projects view.

This mapping does not grant project creation or mutation, artifact access, job submission, provider execution, export, delivery, or agent execution. Each such operation continues to require its own current authority at its effect boundary. Anonymous sign-in remains navigation-only and does not create a workspace continuation or assert membership.

**Verification.** The focused `tests/pdp-experience-identity-handoff.test.mjs` selector passed 6/6 and asserts the exact route/scope mapping, caller-input boundary, and retained Shared-owner gate. After the source edits settled, `pnpm generate:product-definition-manifest` regenerated the Media portable manifest and Explorer index and reported 381 source-derived records plus the manifest projection (382 total); the source-index note in `gaps.yaml` matches that count. These are derived projections, not source authority. This records local definition evidence only and asserts no status, currentness, or acceptance; Lifecycle semantic currentness, independent PDP review, Shared acceptance, and runtime admission remain pending.

**Negative acceptance.** Reject an unregistered or mismatched return target, any arbitrary URL/path, missing or substituted requested scope, caller-selected scope expansion, a workspace other than the exact user selection, tenant/principal mismatch, additional body fields, and any use of extra Shared grants to widen Media capabilities. If Shared denial, stale evidence, identity/challenge mismatch, UNKNOWN/UNAVAILABLE, or PostgreSQL failure occurs, do not replace the current preference and do not return `204`; preserve the prior confirmed selection. A successful return never substitutes for operation-level authorization. Shared owner acceptance/configuration of the exact target and scope, current contract receipt, provisioned membership, and runtime admission remain pending; this decision establishes none of them.


### PXD-294 — Bind J-01 project-list pages to current identity and membership

**Authority.** Delegated Media technical product-owner decision for the existing PDP-1 `media.operation-slice.list-projects` query. Shared remains the owner of authentication and membership authority; this decision does not admit runtime execution or replace independent PDP-1 review.

**Source basis.** J-01 defines an authorized project collection observation. PXD-293 fixes the Media return target and exact requested scope and defines `PUT /api/v1/workspace-context` as the host adapter that persists the latest user-selected workspace preference only after the correlated Shared continuation returns fresh current `ALLOWED`. The preference supplies a selector retained by Media, not membership or authorization. The existing PDP-1 operation closes the list request to `workspaceId` plus optional opaque `pageToken`; the host compares the requested workspace with the preference keyed by verified tenant/principal, then re-resolves current Shared membership and project policy for each page. The existing PDP-1 `media.operation-slice.inspect-project` query resolves one exact project and its current head revision; its `projectId`, `workspaceId`, and `headRevisionId` identify the candidate row's exact Media project-read target. PXD-261 binds a Media PolicyEngine ALLOW to the exact verified request, while PXD-295 binds current policy decisions to the same tenant, principal, workspace, membership revision, operation, and target. These sources support per-project list visibility through the existing inspect operation and do not define a separate list-specific project-read permission. The exact source anchors are `.product-experience/pdp-1-domain-data/operations.yaml#individualOperationContracts/records/@id=media.operation-slice.list-projects`, `.product-experience/pdp-1-domain-data/operations.yaml#individualOperationContracts/records/@id=media.operation-slice.inspect-project`, `.product-experience/pdp-1-domain-data/domain-objects.yaml#media.domain.project`, `.product-experience/pdp-1-domain-data/domain-objects.yaml#media.domain.project-revision`, `.product-experience/pdp-1-domain-data/authority.yaml#ownerDefinedPdp10AuthorityScopes/identityScope`, `decision-log.md#PXD-261`, and `decision-log.md#PXD-295`.

**Decision.** Preserve the client wire request as exactly `{ workspaceId, pageToken? }`. The host supplies tenant and principal from verified identity. It loads the latest exact selection preference keyed by that verified `(tenantId, principalId)` from Media's existing PostgreSQL authority and requires the requested `workspaceId` to equal that value. The selection preference is not authority; it contains no Shared evidence and cannot satisfy the separate current-membership or Media project-read checks. A missing preference returns `UNKNOWN_OBSERVATION` with `AUTHORITY_UNAVAILABLE` and no rows or token; a mismatching workspace assertion is `ACCESS_DENIED` with no rows or token. Never derive workspace from the Shared response. For this direct-user operation, bind `delegationRef` to `media.delegation.none.v1`; caller-supplied identity or role claims cannot create or replace authority. Derive `identityEpoch` only from the verified OIDC access-token `iat` claim in Unix seconds; missing or future `iat` denies before query. Identity epoch and Shared membership revision are separate values and are never substituted for one another.

Before every page read, resolve direct current Shared membership and require `ALLOW` for the exact `media.operation-slice.list-projects.v1` scope. Bind the current membership revision, granted scopes, check time, and membership expiry to the host tenant, principal, retained workspace, and exact requested scope. This direct resolver response has no continuation receipt or continuation expiry; those apply only to the initial handoff and do not gate later pages. Ignore any additional Shared grants for Media authorization. Re-resolve on every continuation and require the same membership revision bound to its page token; revocation or revision change denies before rows are returned. Missing, invalid, future, expired-membership, unavailable, or unknown authority returns no project rows or next-page token.

For each candidate project row, separately evaluate the current Media PolicyEngine using `actionClass=READ`, `operation=media.operation-slice.inspect-project`, `targetType=MEDIA_PROJECT`, and `targetId` equal to the row's exact `projectId`. `MEDIA_PROJECT` is the Media-owner-defined canonical PolicyEngine target type for `media.domain.project`; do not create another permission or action alias. Bind `tenantId` and `principalId` in the top-level verified request context, require them to match `verifiedContext`, and bind the verified OIDC `identityEpoch` from the token `iat` as Unix seconds. Bind the attributes `actorPrincipalId`, `identityEpoch`, `workspaceId`, `membershipRevision`, `operation`, `policyTargetType`, `policyTargetId`, and `headRevisionId` to the host-verified principal and identity epoch, retained workspace, current membership revision, exact inspect operation, exact project target, and exact current head returned for that row. Include the row only for a current, authoritative, unexpired ALLOW whose trusted decision context matches the complete request and head. A DENY omits that row. An UNKNOWN, unavailable, stale, expired, or mismatched decision aborts the whole page with the existing `UNKNOWN_OBSERVATION`/`AUTHORITY_UNAVAILABLE` result, no rows and no next-page token; do not return a partial page. `OBSERVED` requires every candidate row to resolve to a matching ALLOW or DENY at the page observation time. Shared membership remains a separate necessary check and is not project-policy ALLOW.

Compute the stable query fingerprint over the exact workspace query and full trust tuple `[tenantId, principalId, workspaceId, identityEpoch, delegationRef, requestedScope, membershipRevision]`. Validate check time and expiry on every page, but do not place refreshed check timestamps in the stable fingerprint. Bind each opaque page token to that fingerprint, tuple, revision, exact snapshot, and cursor. The cursor itself is not recursively hashed into the fingerprint. This query grants no write, artifact-byte, source-use, provider, or delivery authority.

**Limits.** PXD-294 remains a PDP-1 definition for the existing list query; its operation identity and client request schema are unchanged. PXD-293 and the linked PDP-2/J-01 bindings separately define the host selection adapter and non-authoritative preference. Runtime admission stays `NOT_ADMITTED`; independent PDP-1/PDP-2/PDP-3 review, Shared contract acceptance/allowlisting, provisioned membership, and deployed provider bindings remain open. No production behavior is claimed.

**Negative acceptance.** Reject missing or future OIDC `iat`, caller or role-claim delegation, absent retained selection, workspace mismatch or workspace derived from Shared output, missing/denied/expired/wrong-scope membership, and any page continuation with a changed identity tuple, query, snapshot, or membership revision. A later confirmed selection replaces the prior preference; requests from an older session whose workspace assertion differs from the current preference fail with no rows or token and must reselect. Never return rows or a next-page token for unavailable or unknown membership authority. Never substitute a new permission alias, target type, target ID, workspace, membership revision, or head revision; never include a row without a current authoritative ALLOW matching its exact verified tenant, principal, workspace, membership revision, `media.operation-slice.inspect-project` operation, `MEDIA_PROJECT` target and current head. Omit a row on DENY. If any candidate's policy decision is UNKNOWN, unavailable, stale, expired, or mismatched, return no partial page and no token. A project-read decision does not establish artifact-read, source-use rights, processing, or delivery authority.


### PXD-295 — Bind native lifecycle visibility to current workspace membership

**Authority.** Delegated Media technical product-owner definition for the existing native lifecycle feed, checkpoint, and terminal-readback operations. Shared remains the authority for OIDC identity and workspace membership. This decision does not admit runtime behavior or replace independent PDP review.

**Source basis.** PXD-268 defines the standalone native feed and its PXD-261 policy decision reference but keys rows and checkpoint progress by tenant/principal. The feed, checkpoint, and terminal readback operations have no workspace input or membership revision. The production policy adapters currently fail closed when workspace binding is absent. PXD-293 already establishes the host-retained exact workspace selected for J-01; membership for that project-list scope does not grant lifecycle visibility. Returning tenant-wide rows to a member of one workspace would disclose other workspace activity.

**Decision.** Preserve the four existing operation identities and require one exact Shared requested scope per operation: `media.operation.lifecycle-events.read.v1`, `media.operation.lifecycle-events.checkpoint.read.v1`, `media.operation.lifecycle-events.checkpoint.ack.v1`, and `media.operation.job.lifecycle-ref.read.v1`. The host supplies the workspace retained from the authenticated selection path under PXD-293. Callers cannot add or substitute a workspace in query, body, header, event, or Shared response data.

Before every feed page, checkpoint read, checkpoint ACK, or terminal readback, resolve current Shared membership for that retained workspace and the operation's exact scope. Require `ALLOW`, the exact scope in `grantedScopes`, a nonblank `membershipRevision`, `checkedAt` no earlier than 30 seconds before current time and no more than 5 seconds in the future, and `membershipExpiresAt` after the operation's disclosure or ACK commit. Ignore additional grants. Separately require the current PXD-261 Media PolicyEngine `ALLOW` bound to the same verified tenant, principal, workspace, membership revision, exact operation, and target. `authorityRef` remains the request-scoped PolicyDecisionRecord `decisionId`; it is never the Shared membership revision.

Return only lifecycle rows with an immutable `workspaceId` recorded by the canonical source owner at the authoritative transition and exactly matching the retained workspace. Do not infer it from tenant, principal, project use, neighboring events, or caller input; do not backfill historical rows. Omit rows mapped to other workspaces. If a page encounters an unmapped or contradictory row, return typed `UNAVAILABLE` without a partial page, delivery receipt, next cursor, or checkpoint progress. Terminal readback authorizes the exact requested alias before lookup, then discloses only a job whose persisted workspace mapping matches; missing mapping is `UNAVAILABLE`, and an alias for another workspace remains nondisclosing not-found.

For this workspace-bound delivery path, assign contiguous `nativePosition` values per trusted `(tenant, exact workspace, lifecycle family)` so filtered pages do not reveal positions of other-workspace events. Key the fixed `media.lifecycle.v1` checkpoint by `(tenant, verified principal, exact workspace)`. Bind opaque cursors and delivery receipts to tenant, principal, workspace, operation scope, membership revision, query/feed revision, checkpoint version, contiguous workspace positions, and immutable event fingerprints. Refresh and validate membership on every operation; `checkedAt` is not part of the stable fingerprint. A cursor from an older membership revision returns `RESET_REQUIRED`; an old-revision ACK receipt conflicts without advancing. A fresh authorized checkpoint read may issue a cursor from the preserved last-ACKed workspace position. Keep the client query, envelope-only `MediaPublicLifecycleEvent v1`, and event payloads unchanged; workspace and membership revision remain trusted host and opaque progress context.

**Negative acceptance.** Reject caller-selected workspace or asserted membership, scope widening through extra Shared grants, tenant-wide or cross-workspace rows, inferred/backfilled workspace mappings, and stale, denied, unavailable, expired, wrong-scope, or revision-mismatched membership. Never skip an unmapped row or advance its checkpoint. Never reuse a cursor or ACK receipt across workspace or membership revision. Never substitute `membershipRevision` for `authorityRef` or treat membership as source rights, consent, provider, or delivery authorization.

**Limits.** This is a Media source definition only. Source-owned workspace mapping, feed writers, policy adapter, current Shared resolver integration, and route/runtime behavior remain implementation work. Shared scope allowlisting and membership provisioning, independent PDP review/currentness, owner acceptance, and runtime admission remain unresolved. No public schema change, policy `ALLOW`, acceptance, or Build status is claimed.


### PXD-296 — Set Media control-plane targets and capacity guardrails

**Authority.** The user delegated this specific technical product-owner decision in the active task. It defines Media's engineering targets and resource-reservation rule; it does not impersonate independent PDP review or Media SRE/runtime-operations approval.

**Source basis.** PDP-0 `NFR-PERF-001` already proposes p95 300 ms for status/metadata at 50 requests per second and p95 500 ms for bounded job admission when store, policy, capacity, and exact source registration are healthy. `NFR-COST-001` requires finite per-job bounds for every applicable resource dimension and blocks admission when one is unknown. `NFR-SLO-001` requires a named deployment, runtime-operations approval, and deployment-specific evidence. The prior 81-job local diagnostic is a single observation, not a target-calibration set; its completion p95 and RSS values do not set these targets. The test-only no-provider harness is not an admitted workload.

**Measurement semantics.** The Linux kernel's cgroup v2 PID controller documents `pids.current` and `pids.max` in terms of tasks/TIDs, including threads and descendants ([kernel documentation](https://docs.kernel.org/admin-guide/cgroup-v2.html#pid)). The test profiler reports this dimension as task count and labels its periodic maximum as a sampled peak.

**Decision.** Apply the existing control-plane p95 targets at offered job concurrency 1, 16, and 64. The metadata/status target remains p95 ≤300 ms at 50 requests per second. The bounded job-admission target remains p95 ≤500 ms when the required authorities and storage are healthy and each source reference is registered. These targets measure the control plane through its serialized durable admission/read response; model inference, rendering, simulation, encoding, and later job completion remain separate provider/profile-specific measurements. Do not publish a single Media-wide processing-completion SLO across heterogeneous modalities.

Each 1/16/64 tier is a distinct capacity profile, not a request to silently cap the 64 tier at a smaller concurrency. The named reference profile is one Media control-plane replica on a pinned Temurin JRE 27 image, with provider/model/render/encode/native-worker execution excluded. It holds 50 status/metadata requests per second and 50 bounded job admissions per second while keeping the selected 1, 16, or 64 durable jobs in flight. The owner-defined fixed service baseline is 0.5 CPU cores, 1,024 MiB, 64 Linux cgroup tasks (including JVM threads), and 128 open file descriptors. Each in-flight control-plane job reserves 0.1 CPU cores, 128 MiB, zero additional OS processes or Linux cgroup tasks, and 8 open file descriptors; durable job records do not create OS tasks, and provider/worker tasks use separate profiles. Tier cgroup hard limits are 2 CPU cores/4,096 MiB/128 tasks at concurrency 1; 4/8,192/128 at concurrency 16; and 10/16,384/256 at concurrency 64. Each tier also has a 4,096 open-file-descriptor limit per service process. The sum of baseline and in-flight reservations is below 80% of each tier's hard limit. The 20% headroom is reserved for GC, background threads, traffic variance, and recovery jitter. These are owner-selected qualification targets, not measurements or inherited Helm values.

Qualification uses the existing NFR-PERF protocol: freeze the deployment/environment, build, fixture, load schedule, and instrumentation; run 30 warmups and at least 1,000 initiated measured operations (or five minutes at fixed rate), repeat three times, and retain p50/p95/p99, all outcome strata, saturation, and external-work intervals. A tier passes only when the full declared in-budget load is serviced with exact durable outcomes; a partial completion, retry loop, or `NOT_ADMITTED` response is not a pass.

Linux `pids.current` and `pids.max` count tasks (TIDs), including JVM threads, so the recorded resource is task count rather than process count. For GPU/VRAM, storage, network, wall time, retries, and monetary cost, each exact capability/provider profile must declare and measure its own finite `NFR-COST-001` budget; dimensions that do not apply must be explicitly declared, not silently treated as zero. The control-plane profile does not establish provider budgets. Unknown applicable budgets or measurements block qualification and provider dispatch. Above the capacity profile, use only the operation's source-defined typed refusal before durable admission or provider effect; if no such refusal is defined, that path remains unadmitted.

**Negative acceptance.** Do not count denied, invalid, over-budget, timed-out, or unknown work as successful capacity; report each outcome separately. Do not infer headroom from host CPU count, JVM heap, sampled process RSS, candidate Helm limits, or a no-provider fixture. Do not promote the historical p95 values to latency targets, claim a deployment SLO from local measurements, or infer provider/model qualification.

**Limits.** This owner decision resolves the control-plane qualification envelope and reservation rule only. The reference profile is not yet provisioned; exact application of the limits to an admitted deployment, provider-specific resource/cost budgets, production availability/error SLO, RPO/RTO, restore/soak targets, runtime-operations approval, and repeated representative 1/16/64 observations remain open under `NFR-SLO-001` / `NFR-DEC-SLO`. The NFR stays unqualified and the `service-observability` task remains OPEN until those measurements and approvals exist.


### PXD-298 — Bind J-12 to the canonical composited-video operation

**Authority.** The user delegated this exact Media technical product-owner decision: bind J-12's deterministic 2D animation example to the existing canonical composited-video operation. This decision defines one local engineering example only; independent PDP review, runtime admission, owner rights, profile qualification, and broader J-12 journey acceptance remain open.

**Source basis.** J-12's finished-asset outcome is `media.goal.finished-asset` in `journey-catalog.yaml`. PDP-1 already defines `media.operation.capability.media-animation-output-output-composited-video` with one `versioned-animation-scene` input, one `requested-output-profile` input, no extra parameters, and one typed `declared-animation-output-artifact` on success. The source-free deterministic renderer is `MediaDevAnimationRuntime`; the DEV_ONLY project-bound route is `MediaDevAnimationRoutes`. The corresponding exact-source durable job and output readback are exercised by `MediaDevAnimationIT.canonicalCompositedVideoJobPersistsExactResultAndOutputAcrossLauncherRestart`. The J-12 journey contract links this decision as definition-only evidence.

**Decision.** Bind this single reproducible scene to that existing operation: 320×180 pixels, opaque `#101828` background, 48 frames at rational 24/1 fps, no image assets, and one `moving-box` rectangle at `(20,64)` sized `42×36` and colored `#FFB020`. Its keyframes are frame 0 at `(0,0)` and frame 47 at `(180,12)`; both use scale `(1,1)`, opacity 1, and `LINEAR` easing. Register the exact JSON bytes as an immutable scene version. Bind `input1` to that exact `artifactId@versionId` (`artifactType=versioned-animation-scene`, media type `application/json`) and bind the project's exact revision to the same scene version. Bind `input2` to `profileRef=media.dev.animation.j12-h264-320x180-24fps-48f@1` (`artifactType=requested-output-profile`); `parameters` is empty. The selected local profile is 320×180, 48 frames, 24/1 fps, H.264 via `libx264`, MP4, `yuv420p`, BT.709 TV range, CRF 14. Its exact FFmpeg and ffprobe versions remain in the accepted profile-configuration digest. The DEV_ONLY request is `POST /dev/v1/projects/{projectId}/revisions/{revisionId}/animation-output`; the canonical operation identity and version remain the existing PDP-1 operation above, not a new operation or action contract.

On `SUCCEEDED`, return exactly one `declared-animation-output-artifact` with its canonical immutable `artifactId@versionId`, `video/mp4` media type, byte length, and SHA-256 digest; preserve the exact operation, input source, output profile, and digest in result provenance. The canonical job and result readback must resolve the same durable job and exact output after launcher restart. Preserve PDP-1 states `implementationState=UNKNOWN`, `qualificationState=NOT_EVALUATED`, and `runtimeAvailability=UNKNOWN`; success means this local render completed and the output was registered, not that the implementation or profile is generally qualified. `REJECTED` and `UNKNOWN_OUTCOME` carry no output claim. Unknown work is reconciled under the same request/job identity before any retry.

At each effect boundary, use the authenticated tenant, principal, and workspace, the exact current project revision, current operation-specific policy, canonical job authority, exact source-version lookup, and current PROCESSING rights. The disposable integration fixtures are TEST-only and assert wiring/recovery; they do not create a real owner statement, production rights, admission, or qualification. This binding does not map J-12 to recorder-specific `media.operation.action.submit-render` and does not change that operation's unrelated journey use.

**Negative acceptance.** Refuse a missing, stale, foreign, or mismatched project revision; source aliases or a `sourceRef` other than the exact input version; unsupported or mismatched profile identity/version/configuration; malformed or unsupported scene content; absent, denied, expired, or revoked source PROCESSING authority; or unavailable durable job/registration authority before rendering or registration. Do not render or register after a denied preflight. A changed request under a reused requestId conflicts; an accepted or uncertain request replays/reconciles only its original job and never starts a second render while the prior effect is UNKNOWN. Rejected and unknown outcomes expose no output artifact. Never infer owner rights, membership, production qualification, or P1 runtime admission from a TEST fixture or local render.

**Limits.** This decision source-defines one exact scene/input/operation/output binding for J-12. It leaves the broader journey's screen/action/state/channel bindings, independent acceptance, deployed owner authority, current real PROCESSING rights, provider/runtime admission, and profile qualification unchanged and unresolved.


### PXD-297 — Bind one J-13 DEV-only plan, profile, and output chain

**Authority.** User-delegated Media technical product-owner decision for one local J-13 engineering binding. It does not grant owner source rights, approve a provider effect, replace independent PDP review, or admit a P1 operation.

**Source basis.** PXD-253 selects the exact J-13 local GLB frame and opaque coordinate, axis, unit, and loss-policy references. PDP-1 `media.operation.spatial-export.execute.v1` requires an exact source artifact/version, geometry plan, target profile/version, source/target coordinate and registry references, and loss policy; its `EXPORTED` result additionally requires an output artifact version, registration result and receipt, and conversion report. The J-13 route uses the existing `SpatialRigEngine`, `MediaDevRigSpec`, and `MediaDevRigRuntime` on the exact project-revision/rig/texture path. The current J-13 journey still records P1 runtime and producer-output join as NOT_ADMITTED; the local path has no P1 output-registration receipt or admitted conversion report.

**Decision.** Supplement PXD-253 only for the existing `POST /dev/v1/rigs/operation-bindings` DEV_ONLY path. Bind its deterministic operation snapshot to this exact source tuple: current project ID, revision ID and canonical revision digest; the exact registered rig-spec artifact/version, content digest and canonical parsed-spec digest; the SHA-256 of the caller's exact animation-intent text; PXD-253 frame reference/version; and every texture named by the rig spec, in declared asset order, with its exact tenant, artifact ID, version ID, content SHA-256, media type, and byte length. Include `planProfileDecisionRef=PXD-297` in the plan definition. Hash the canonical JSON plan definition with SHA-256. Its full digest is the plan version (`dev-sha256:<64 lowercase hex>`); its deterministic reference is `media.dev.j13.geometry-plan.` followed by the first 31 lowercase hex characters. The plan carries `DEV_ONLY_DERIVED_IMMUTABLE_BINDING_NOT_P1_ISSUED`. Any changed project revision, rig or texture version, intent, coordinate reference, or plan input creates a different plan identity and profile configuration.

Derive each profile descriptor as canonical JSON over `scope=DEV_ONLY`, its exact `profileRef`, kind, and configuration. Its configuration digest and profile version are the full SHA-256 (`dev-sha256:<64 lowercase hex>`); its profile ID is `media.dev.j13.<kind>.` followed by the first 24 lowercase digest characters. The scene profile binds the exact plan, animation intent, rig and ordered texture versions. The video profile binds the declared width, height, rational frame rate, frame count, H.264 `libx264`, `yuv420p`, and the bounded request CRF. The spatial-export profile binds the exact plan and rig version, GLB 2.0 binary format, PXD-253 coordinate frame and registries, the declared loss policy and fields, and the GLB slot. Profile IDs and versions are DEV_ONLY derived references; none is P1-issued or a general profile-registry entry.

Use only PXD-253's right-handed `+X/+Y/+Z`, `Y`-up frame, metre positions, and `XYZW` unit quaternions. Source and target frame, axis, and unit references must match exactly; this example performs no coordinate conversion. GLB animation time is `FLOAT32_SECONDS`; the only declared loss is `FLOAT32_APPROXIMATION` for `animation.inputTimeSeconds`, `animation.outputTranslation`, and `animation.outputRotation`. Missing or substituted frame, axis, unit, loss, source, plan, or profile identity rejects before rendering or registration.

Keep the three stage outputs distinct: the 3D-animation stage writes the versioned JSON scene descriptor; the composited-video stage owns exactly slot `video` (`video/mp4`); and spatial export owns exactly slot `glb` (`model/gltf-binary`). The manifest is a separate DEV_ONLY lineage artifact, not a fourth P1 stage output or registration receipt. A local completed job may report the exact four DEV artifacts (scene, manifest, video, GLB), versions, media types, byte lengths, digests and lineage, but it remains `DEV_ONLY_SUCCEEDED` with P1 admission `NOT_ADMITTED` and qualification `NOT_EVALUATED`.

**Negative acceptance.** Do not apply this plan, frame, profile, texture order, or output allocation to another source, project, revision, rig, coordinate convention, or destination. Reject stale/missing project revisions, mismatched source versions, omitted/reordered/foreign texture versions, mismatched plan/profile references, unsupported coordinate or loss references, and any request that cannot bind every stage and output to the same exact source tuple. Do not infer conversions, axes, units, profile defaults, owner rights, registration receipts, conversion reports, viewer parity, or production qualification. Preserve the current tenant/workspace/source-rights checks on every call and replay. Do not map this operation to the recorder-specific submit-render contract, report the P1 spatial export as `EXPORTED`, or change the J-13 journey's P1 admission, acceptance, or qualification state.

**Limits.** This decision source-defines one reproducible DEV_ONLY binding using the existing rig engine. It supersedes PXD-253's “no runtime route” limit only for this exact local operation-binding path; PXD-253's profile selection and no-conversion boundary remain unchanged. It creates no general plan/profile issuer or coordinate registry, no P1 output receipt, no current owner rights, no independent coordinate/visual qualification, and no production admission.


### PXD-299 — Bind J-18 to the existing canonical render job

**Authority.** The user delegated this exact technical product-owner decision by selecting the focused J-18 implementation plan. This defines one DEV_ONLY composition profile and its existing-operation mapping; it does not grant rights, admit runtime behavior, replace independent PDP review, or qualify a production profile.

**Source basis.** P0 J-18 requires a versioned composition render with exact graphics and a declared audiovisual/color profile. `media.compose.multitrack-timeline` returns a local composition candidate and does not commit a project revision or create a rendered delivery. PXD-288 already defines `media.operation.action.submit-render@1` over the existing canonical job owner but specializes the recorder profile and result. The reusable launcher composite renderer already implements bounded FFmpeg composition with audio mixing, positioned PNG overlays, color, captions, probing, and cancellation; the separate DEV composite route's request ledger is not the canonical job or artifact owner.

**Decision.** Bind J-18 to the existing `media.operation.job.submit.v1` → `media.operation.action.submit-render@1` path at `POST /api/v2/jobs`; add no operation or route. Resolve only an exact committed project revision and its exact timeline snapshot into an immutable plan and ordered source snapshot. Keep `media.compose.multitrack-timeline` at its local-draft scope; do not treat an unsaved draft as committed project state. Require the explicitly selected owner profile ID `media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25` at profile version `1`, resolved by the existing `media.recorder.value.render-profile.v1` owner for the exact tenant, project, and revision. Its profile identity and configuration digest bind 640×360 letterboxed MP4, CFR 25/1, H.264/AAC, BT.709 limited-range output, brightness 0.05, explicit per-clip gains (narration 0.0 dB, music −12.0 dB), a −1.0 dBTP limiter, one PNG overlay at (20,100) with opacity 1.0 over the overlay clip's exact half-open STORY interval, and burned plus muxed captions with one durable WebVTT companion iff the exact committed plan contains one or more CAPTION source occurrences. Embedded audio is excluded. Every VIDEO, AUDIO, OVERLAY, and CAPTION source remains an exact immutable artifact version in the snapshot and current PROCESSING rights check.

The canonical job owner retains request identity, admission, exclusive attempt claim/fence, cancellation and finality. The existing composite renderer returns only independently verified temporary bytes to the canonical output-registration owner. A completed J-18 result requires exactly one immutable playable MP4, required caption companion parity, exact request/job/revision/plan/profile/source/rights/result-authority joins, successful independent decode/probe, and exact attempt/fence readback. The result is local rendering only; delivery is a separate operation. Canonical submit-render request identity is tenant+authenticated principal+requestId; legacy submit-job identity remains tenant+requestId.

**A2/A3.7 attribution-slate disposition.** For the initial J-18 scenario, the declared attribution slate is owner-authored content in the exact immutable PNG `OVERLAY` source already selected by the committed timeline (`ov-1`, rendered at the profile's declared placement and interval). Its source version and current `PROCESSING` rights are mandatory. This reuses the selected J-18 overlay path; it does not add a `CREDIT` track or invoke the recorder-specific credit-slate compiler, which this profile does not select. Attribution text, authorship, and placement are supplied explicitly by the project owner and are never inferred from metadata or generated by the renderer. This disposition is limited to the J-18 scenario and does not define general credit behavior.

**Negative acceptance.** Reject any omitted or different profile, unknown/duplicate/missing clip control, stale or uncommitted revision, source/profile/plan digest disagreement, unsupported graph or output-grid boundary, missing/expired/revoked source rights, duplicate publication, unverified output, or stale attempt fence. For the J-18 scenario, reject a missing, changed, unregistered, or unauthorized credit-bearing `ov-1` source; never infer attribution text, authorship, or rights from metadata. Do not infer gain, color, overlay, caption, or profile defaults; do not silently round or retime; do not use the DEV composite request ledger as job finality; do not deliver; and do not claim success for an unavailable or ambiguous owner result. TEST fixtures do not establish real owner rights.

**Limits.** PXD-299 defines one source-owned DEV_ONLY J-18 composition binding. PDP-1/PDP-3 independent review, runtime/transport admission, a configured private development installation, owner-issued current source rights, real authenticated project inputs, and production qualification remain open. No PXD acceptance, source-rights grant, runtime admission, or task closure is claimed.

### PXD-300 — Bound the coherent job-list query

**Authority:** Delegated Media product-semantic-owner authority recorded on `media.operation.job-list.v1` under `EXECUTE-MEDIA-PDP-0-3-38-TASKS`. This decision resolves the missing operation query deadline only; it does not admit the HTTP route or establish production qualification.

**Source basis:** `media.operation.job-list.v1` requires one bounded tenant/principal-scoped snapshot, store-issued `readVersion`, same-observation `observedAt`, no partial list when an exact observation is unavailable, and distinct `UNKNOWN_OBSERVATION` versus `UNAVAILABLE` outcomes. The current PostgreSQL pool-acquisition timeout bounds connection acquisition only and is not the query budget.

**Decision:** Bound the single PostgreSQL statement that reads the coherent job-list snapshot to 5000 ms after a pool connection is acquired. A PostgreSQL statement timeout returns `UNKNOWN_OBSERVATION` with no rows, `readVersion`, or `observedAt`. Pool acquisition keeps its existing independent timeout. This is a synchronous read budget for at most 1000 rows; it is not an execution wait or a guarantee that every valid query completes within the budget.

**Negative acceptance:** Never return rows accumulated before timeout, convert timeout to an empty successful result, synthesize snapshot metadata, or classify an unestablished snapshot as `UNAVAILABLE`. Do not reuse the pool-acquisition, job-execution, or provider HTTP timeout as this operation's query budget. Storage failures unrelated to query cancellation remain `UNAVAILABLE`.

**Limits:** This decision defines the query deadline and timeout outcome for the existing bounded list operation. The current v1 route remains NOT_ADMITTED for canonical production use pending qualified host identity, complete route parity, and independent runtime acceptance.


### PXD-301 — Bind DEV_ONLY rendering of a persisted ScenePlan

**Authority.** The user delegated Media implementation and technical product decisions for the selected storyboard task, including a narrowly scoped source-linked definition change where the existing contracts do not define the shot-to-render mapping. This decision defines one DEV_ONLY preview use of a saved plan. It is not owner source-rights evidence, a reviewer decision, PXD-277 admission, P1 runtime admission, independent PDP acceptance, or release authority.

**Source basis.** PXD-235 binds an immutable ScenePlan to exact ordered SceneGraph versions and one exact Timeline snapshot, and explicitly forbids inferring a SceneGraph-to-Timeline node mapping. It preserves authored rational STORY intervals, gaps, and overlaps without deriving fill, transition, composition priority, or render order. PXD-277 makes its SceneGraph resolver a metadata-only query; graph rights and review remain UNKNOWN there, and it returns no graph payload. PDP-1 `media.domain.timeline` defines exact immutable clips by clip ID, exact ArtifactVersion, sourceIn/sourceOut, storyStart, and storyDuration, while leaving source-to-story conversion and overlap policy undefined. The existing DEV project renderer already resolves exact clip sources under current workspace source-use authority and uses `AnimationRenderer` for bounded GIF output.

**Decision.** Extend the existing loopback DEV_ONLY `POST /dev/v1/projects/{projectId}/renders` request with an optional `storyboardRenderBinding`; add no route, operation identity, Timeline mutation, or production API. The binding has exact fields `scenePlanId`, `semanticVersion`, `gapPolicy`, and `shotBindings`; `gapPolicy` must be `BLACK`, and every `shotBindings` row has exactly `sceneId`, `shotId`, `clipId`, and `layerOrder`. It names one exact persisted ScenePlan edition and supplies one explicit mapping row for every planned shot. For the existing still-image GIF renderer, each shot must name exactly one source ArtifactVersion. Each row identifies the exact authored `sceneId` and `shotId`, one exact `clipId` in the plan's bound Timeline snapshot, and a unique non-negative `layerOrder`. The host resolves the saved edition by tenant, principal, project, plan ID, and semantic version; it requires the request revision and timeline to equal the plan's bound exact ProjectRevision and Timeline snapshot and requires the project head still to be that revision. Each mapped Timeline clip must carry the exact ArtifactVersion named by that shot's sole `sourceVersionRefs` entry; every shot is mapped once and no unrelated clip is consumed. The caller mapping is explicit: neither the SceneGraph ID nor similar scene/clip names create a mapping.

The render consumes only the exact saved ScenePlan's authored shot source references and rational STORY intervals plus the explicitly mapped Timeline clips' exact source versions and sourceIn/sourceOut. It does not read SceneGraph content bytes or interpret adapter-private scene payload; the SceneGraph references remain plan provenance. The renderer uses the plan's exact STORY timebase and origin, subtracting `originTicks` to place the declared origin at output time zero with checked integer/rational arithmetic. It refuses negative or unrepresentable results and any interval boundary that the selected GIF frame rate cannot represent exactly; it never rounds or clamps. It preserves each authored half-open interval as-is, including gaps and overlaps. The request must explicitly select `gapPolicy=BLACK`; black is emitted only for the uncovered intervals the plan actually leaves. `layerOrder` is the explicit back-to-front compositing order for overlapping mapped shots. The current preview renderer refuses non-empty transition specs and unsupported/multiple-source mappings rather than dropping or inferring transition behavior. Scene and shot authored order remains separate lineage and is never replaced by time sorting.

Before any source bytes are read, the existing project-render runtime must establish the exact source artifact versions, current workspace-scoped PROCESSING rights/policy, and render admission. Those checks and the final pre-registration revalidation remain owned by the existing canonical project renderer and artifact registrar. Missing, UNKNOWN, denied, revoked, or stale rights, unavailable admission, a stale project head, or any binding mismatch produces a typed refusal with no source-byte read, render, or registered output. The immutable result lineage records the exact ScenePlan edition, bound revision/timeline, STORY timebase, authored scene/shot identities and intervals, clip mapping, layer order, source versions, output digest, and DEV_ONLY preview disposition. This is a local preview; it is not review approval, delivery, publication, or production qualification.

PXD-277 remains unchanged and NOT_ADMITTED: its metadata query still grants no SceneGraph-content use, rights, review, render, or admission. This DEV_ONLY preview consumes explicit exact shot ArtifactVersions under the project renderer's separate current source-use authority and does not claim a SceneGraph render or graph-review result.

**Negative acceptance.** Refuse an absent/stale/foreign saved edition; revision or Timeline mismatch; stale project head; missing, extra, duplicate, reordered, or foreign shot mapping; clip outside the exact bound Timeline; ArtifactVersion mismatch; a shot with zero or multiple exact source versions; source authority UNKNOWN/denied/revoked/stale; missing explicit black-gap policy or layer order; nonzero-origin underflow; non-integral output-frame boundary; transition not supported by the selected renderer; or unavailable/exhausted renderer before reading source bytes or registering output. Never infer clip identity from SceneGraph identity, scene names, source similarity, or time proximity; never use a latest version; never fill an authored gap implicitly; never derive overlap priority from authored order or time; and never claim PXD-277 or P1 admission from a DEV render.

**Limits.** This is a source-bound definition for the existing DEV_ONLY GIF project-render lane. It does not define video/audio/caption retiming, transition rendering, multi-source shot composition, arbitrary frame-time rounding, reviewer authority, production operation semantics, PXD-277 admission, P1/PDP acceptance, or release qualification. Those cases remain unavailable until their exact contracts, authorities, and renderer support are established.
