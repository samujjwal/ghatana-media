# Ghatana Media — Feature-Complete Development Execution

**Purpose:** every original Media feature usable and correct on an installed private development host, SDK/CLI/HTTP/gRPC/Studio and all 30 real journeys. Engineering completion, not production rollout or a gtool campaign. Review anchors: Media `7c4b6c3f3e842e4cd62911be31f5a99f06180fdd`, Shared `4e2c1f8326f188dd21590cdc4b9c066ffaed83b3` (newer than reported 13971cded). 103 original tasks: 29 VERIFIED, 73 OPEN (43 engineering + 30 journeys), one optional deferred. Preserve task identities, scope, formal admission, existing acceptance and prior genuinely valid results. This is a technical execution disposition and source review, not a grant of deployment authority, signed acceptance, native test result or task closure.

## Binding execution reset — eliminate bootstrap deadlocks and finish usable vertical slices (2026-12-04)

### New critical findings (do not reimplement completed seams)

1. **Actual token incompatibility:** Media launcher/oidc/OidcAccessTokenVerifier accepts RS256/ES256 only and refuses HMAC. MediaSecurityFilter sets VerifiedOidcBearer, and MediaSharedWorkspaceMembership forwards that original token via AuthGatewayClient to Shared continuation completion/readback and membership/resolve. Shared AuthGatewayJwtCodec requires HS256 and AuthGatewayLauncher uses verifiedGatewayToken with that provider on D-14. The existing exchangeToken contract accepts gateway application tokens, not arbitrary OIDC tokens. The same bearer cannot pass both current verifiers; provisioning alone cannot fix J01. Resolve this first on actual issuer/service roundtrip.
2. **Scope and context gap:** Shared JdbcWorkspaceMembershipResolver and AuthGatewayLauncher limit the finite registry to media.operation-slice.list-projects.v1. MediaSharedWorkspaceMembership is intentionally scoped to first-use and listing; MediaHttpHandler has workspace-context and canonical list paths, including page-revision and separate per-row policy. General source and native policy requests still lack workspace membership. PostgresqlMediaSourceAuthorizationAuthority.workspaceBindingUnavailable() returns requireWorkspaceScope; PostgresqlMediaNativeLifecyclePolicy.ready() similarly refuses workspace-required binding. Do not remove these guards without real trusted context.
3. **Deployment bootstrap gap:** Shared now has continuation/resolver/provisioner, private --workspace-membership-admin, V3–V6, immutable deployer signed binding validator and runtime route projection. Its OPERATIONS.md documents external inputs, not a runnable provisioned deployment. Existing deploy/local-compose.yml is not an admitted signed TLS DEV target. Media bin/media-dev-source-rights exists, checks MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_FILE (root-owned path/parents, no symlinks, exact DB and S3 tuple), actual OIDC operator permission, verified procedural master-report and WAV. No general source registration for every feature is demonstrated. Do not add another provisioning command for the same responsibility.
4. **Real FILE narration owner missing:** 7c4b6c3f3 adds MediaRecorderFileNarrationApprovalReader and exact checks with fail-closed ServiceLoader selection. No durable installed reader or actual writer/owner approval observed. Implement both sides, not another callback. Capture/credit/caption owner ports, mux, decode and restart foundations already exist.
5. **Acceptance is a separate genuine authority action:** Shared config/pdp-acceptance-authority-registry.json has an enrolled owner and distinct qualified reviewer, Ed25519 keys held outside repository, requireDistinctReviewer=true. Existing scripts/sign-shared-pdp-acceptance.mjs and sign-shared-pdp-decision.mjs exist; historical digests remain historical. Current D-14 acceptance not established; all 53 subjects/212 PDP cells stay unchanged. Currentness must be satisfied for the actual gate before admission, not replaced by delegated prose or fixture signature.
6. **Actual host qualification blocked:** reported Docker API HTTP 500 prevented the D-14 revocation selector from executing. Shared runIntegration explicitly requires authentic Testcontainers PostgreSQL and no silent skips. Do not mark unrun tests green. Existing native tests (Media common 283/283, recorder 4/4 focused, prior capture/codec/browser) are scoped. Florence real DEV sidecar is useful, but Whisper CLI is not JNI adapter and Kokoro is not automatically a Piper replacement. Existing source artifact pins remain older Shared revision 025fd9b4; refresh changed actual dependencies, not every artifact.

### Non-negotiable execution rules

- Finish an end-to-end working slice before widening its scope; no SPI without concrete owner implementation, no validation-only class as feature completion, no denial-only case as positive acceptance, no progress claim based on more plans/receipts or arbitrary task count.
- Ordinary engineering choices, compatible source changes and cross-repo work authorized under existing delegation. Actual deployment authority, credentials, source and voice/performance rights, provider qualification and independent reviewer signatures must be genuine. Never generate a replacement for existing trust anchors from an untrusted workload, change the authority registry to approve oneself, weaken production guards or treat owner decision as cryptographic proof.
- Preserve standalone Media: Shared identity/governance, DI sole OCR, native PostgreSQL feed core, Ghatana event bridge and Data Cloud optional. Use existing private DEV issuer deployment, artifact and provider modules, no new platform.
- Maintain existing task register as sole task state, original task conditions and 30 journeys. The numbered steps below are implementation slices, not new registered tasks. Record precise current remaining condition only. Source review, isolated qualification, integrated functional acceptance and formal lifecycle/release admission must not be conflated. If existing admission policy truly forbids proposed source execution, obtain explicit policy-owner decision before work/admission; do not bypass gate or change denominator. Do unrelated authorized work concurrently.

### A — Align authentication first; actual token roundtrip is exit, not another interface

**A1 (Shared owner, security + auth-gateway):** select one explicit DEV OIDC issuer (existing Media deploy/keycloak realm is an available starting point; use actual approved deployment). Configure exact issuer, JWKS URI, access-token audience, tenant claim and subject mapping in both services. The preferred path is to extend Shared D-14 completion/readback/direct resolve with a separately configured public-key OIDC access-token verifier, reusing Shared platform/java/security/adapter/nimbus/JwksJwtTokenProvider (RS256) where suitable. Preserve existing gateway HS256 policy and other routes; no algorithm union or arbitrary issuer, no weakening audience/type/key/tenant/expiry/revocation/audit constraints. Provider synchronous verification is cache-only; implement bounded asynchronous cold-key/rotation handling on the existing gateway execution model. Verify immutable identity once and derive exact tenant/principal from it; access token purpose/type and audience explicitly mapped to D-14. If using a two-audience token, both service audiences must be authentically issued and reviewed; otherwise use an owner-approved audience-bound token exchange preserving issuer, actor, tenant and currentness. Existing exchangeToken is not that contract. Do not accept raw forwarded headers, copy signing secrets into Media or simply label HMAC as OIDC.

**A2 (Media):** keep MediaSecurityFilter, MediaSharedWorkspaceMembership and AuthGatewayClient. Configure AUTH_GATEWAY_URL as actual HTTPS origin with valid trust; local HTTP compose alone does not satisfy it. Exercise real issuer -> Media OIDC -> Shared D-14 using the exact same approved bearer path and actual persistence. The first acceptance selector must fail on wrong issuer/audience/algorithm, malformed access purpose, wrong tenant, expired and revoked membership, and succeed for correct identity. Include real network client and runtime, not mocked gateway. Complete workspace select -> fresh list, continuation replay and revoke. Shared already has exact PXD-293 return-target constant and 120s continuation; no new contract for those unless change required.

**A3 (Shared + Media scope owners):** freeze and review one finite workspace-membership scope registry for all original active operations, rather than incrementally rediscovering scope per feature. Shared owns generic membership eligibility; Media owns operation authorization. Select a bounded generic membership scope or finite role/scope mapping only after explicit source-owner review of existing list-projects semantics; preserve the existing narrow list contract. Update Shared requirements/OpenAPI/catalog/resolver/provisioner and Media mappings together. No wildcard or scope escalation. For queued jobs and live sessions whose user token expires, use existing owner-authorized workload/delegation currentness mechanism or define narrow service-authenticated lookup bound to original actor, tenant, workspace, delegation/expiry and revision. Do not store raw bearer or extend expired token lifetime; absent authentic authority stops effects/disclosure. Require current membership at admit, before effect, publish/reconcile/disclose, with explicit cross-service revoke and in-flight effect semantics.

### B — Deploy the actual private DEV environment once (operator work, not fixture data)

**B1 (deployer, host admin):** choose one isolated nonproduction target with exact DNS/port/DB identity, private object-storage bucket/prefix and workload identities; own the actual issuer and TLS certificates. Use existing deployment/secret tooling. The deployer, not the application test process, generates/obtains and signs the DEV target binding and sets immutable trust pin and workload ACL. Separate migration, service, provisioning principals and secrets. Run Flyway V3–V6 using actual migration credentials, validate V6 least-privilege auth_gateway_workspace_provisioner and pg_control_system read permission; grant login credential out of band. Do not reuse migration credentials, self-authorize against real targets, replace existing keys or use insecure TLS.
**B2:** create the exact existing auth-gateway-membership-admin-bootstrap.v1 JSON via deployment-owned script/config with format, targetBindingRef (raw payload SHA-256 ref), bindingPayloadPath, bindingSignaturePath (raw Ed25519 signature), deployerPublicKeyPath, deployerPublicKeySha256 (DER public key pin), leafCertificatePath, databaseUsernamePath, databasePasswordPath. Target binding format auth-gateway-workspace-target-binding.v1 fields environment=DEVELOPMENT, tlsHostname, databasePort, leafCertificateSha256, serverSystemIdentifier, databaseName. Compute values from actual deployed DB/certificate; validate TLS hostname and pinned non-CA leaf. Install immutable absolute normalized regular non-symlink files with approved permissions and secret ACL, set AUTH_GATEWAY_MEMBERSHIP_ADMIN_BOOTSTRAP_PATH in deployment-owned runtime configuration. Use normal Auth Gateway launcher with only --workspace-membership-admin; stdin strict JSON fields action,tenantId,workspaceId,principalId,requestId,expectedRevision,scopes,expiresAt. Use actual issuer subject/tenant, initial revision zero only for never-created row; grants use stable canonical UUIDv4 and finite future expiry; revoke/expire-now use authored no-scope/no-expiry form. Read persisted revision and direct membership; retries exact fingerprint only, stale CAS denied. Never log tokens, secret paths/contents or private keys.
**B3:** deploy root-owned Media DEV source target allowlist through host admin, using schema media.dev.source-rights-target-allowlist.v1 with exact environment=development, postgresHost, postgresPort, postgresDatabase, s3Endpoint, s3Bucket, s3Prefix. Root-owned path/parents, non-group/other-writable and no symlink; set MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_FILE. Configure actual MEDIA_POSTGRES_JDBC_URL, MEDIA_S3_* target, MEDIA_RUNTIME_ENVIRONMENT=dev and MEDIA_OIDC_REQUIRED=true, MEDIA_OIDC_ISSUER/AUDIENCE and permission mappings. Do not suggest running app as root; deployment installs protected files and app runs restricted workload. Where no authorized host admin exists, request one authorized provisioning act or choose genuinely operator-controlled isolated host; do not manufacture root-owned records.
**B4:** owner issues actual restricted operator permission media:source-rights:dev:provision. Existing MediaDevMasterRuntime can synthesize original nonhuman stems and master/report with digest-bound provenance. Generate through actual approved owner path; use bin/media-dev-source-rights plan then apply with --report-artifact-id --report-version-id --operation --purpose --region --provider-retention --expires-at --correlation-id; bearer supplied by secure stdin (no shell history/log), stable request identity, exact persistent readback. This workflow currently validates only exact procedural master/report and WAV; add existing MediaSourceRightsAdministration owner registration for other authored sources (video/still/script/caption/voice) with actual provenance/consent, not by claiming all uploads are nonhuman. Resolve bootstrap ordering explicitly: owner registration/input staging must be authorized independently of processing rights for that as-yet-unregistered source, never require a grant from a not-yet-existing output. Separate artifact upload/registration authority from processing; no arbitrary source ALLOW.
**B5:** configure MediaSharedPolicyRuntime existing media.policy-snapshot.v1 via MEDIA_POLICY_SNAPSHOT_PATH and MEDIA_POLICY_SNAPSHOT_SHA256; actual scoped rules, durable PolicyAuditSink and V070. Scope actor/tenant/workspace/action/source digest/purpose/region/retention/consent, profile and destination; distinguish owner grant creation from consumption. Provision exact producer/reviewer/subscriber/delegate identities as needed and negative tenant. Use actual persisted readback. Keep private artifacts; no external legal or publication claims. Single deployment-owned plan/apply runbook should orchestrate existing commands, not duplicate implementations.
**Exit:** actual host admin/deployer provisions genuine target once; actual membership, identity, source-right and policy readbacks succeed; repeat idempotently. Engineers use the prepared host without secret custody. If authorized deployer is absent, report that specific role and exact B2/B3 deliverables, not generic missing inputs.

### C — Finish trusted Media execution context and first vertical slice

- Use runtime-contracts MediaVerifiedIdentityContracts, MediaSourceAuthorizationContracts, current workspace preference, existing CanonicalProjectListContext and trusted ingress. Introduce or extend one internal verified workspace/delegation context (not caller field), immutable identity epoch, exact workspace/tenant/actor, scope, membership revision/check/expiry. Resolve source/project ownership from server records. Pass through HTTP/gRPC, job/capture/recorder/render/review/event authorization; for standalone/background workers resolve current owner authority from persisted nonsecret delegation references. Keep workspace preference separate from grant. Do not add raw workspace claims to AuthenticatedPrincipal and assume verified.
- Update PostgresqlMediaSourceAuthorizationAuthority and PostgresqlMediaNativeLifecyclePolicy: readiness reflects real configured resolver/policy/audit dependency, per-request evaluation checks exact trusted workspace context and currentness. Replace constant refusal only with correct verified path; preserve fail-closed. Recheck after policy ALLOW and at effect, publication/replay/disclosure; explicit race tests around revoked membership/source/consent. Rights-aware-cache keys exact authority epoch/actor/workspace/source/version/purpose; no stale permit on outage. Complete actual authorized project create, list, attach and reopen, exact private upload; role/project policy remains separate. No cross-workspace leak or mutation.
- PXD-291 catalog still PENDING/NOT_EVALUATED/NOT_ADMITTED. Qualify actual installed FFmpeg/ffprobe WAV to FLAC 8 kHz mono profile and private immutable destination; actual owner catalog/approval and source rights with measured configuration, binary digests, exact output decode/metadata and limits. Do not replace constant enum with fictitious success. PXD-292 canonical reservation: validate context/rights/budget/profile, atomic job/attempt/intent, fresh claim, EFFECT_STARTED before dispatch, independent decoded per-attempt bytes, canonical artifact registration and T05 terminal + V016 outbox; T04/T05 reconciliation on UNKNOWN, no duplicate dispatch. Public installed SDK/CLI readback exact versions and bytes. Retain 81-job/legacy restart results; run only new canonical authorized seam and original affected cases.
- Close rights-and-policy, rights-aware-cache, J01, J02 and J20 individually if and only if original acceptance fully satisfied. First target a usable installed login -> workspace -> project -> real source -> actual canonical FLAC -> exact terminal readback. A failed step identifies the exact owner/handler and is fixed, not replaced with another negative-only test.

### D — Real FILE narration and source ownership (parallel implementation)

- In runtime-contracts internal MediaRecorderFileNarrationApprovalReader, existing MediaRecorderFileNarrationAuthority/MediaRuntimeRecorderSourceOwnerProvider and providers/aws-postgresql, use existing rights, consent, timeline, provenance and approval authorities; find actual stored approval record, or define narrow owner-approved durable record if absent. Implement write/issue/revoke and read in same delivery: authenticated issuer/performer/voice-right owner as required, exact tenant/workspace/project/revision/timeline/clip, approved script and audio version/digests, purpose, performanceApprovalRef, voiceRightsRef, expiry/revocation/consent, provenance and current version. Owner approval cannot be inferred from actor being file owner or from any matching string. For first FILE recording use actual original performance from consenting/authorized owner or a genuinely lawful stock voice with applicable approval; never claim nonhuman consent for human voice. No voice clone without original consent.
- Register one real SPI implementation via provider META-INF/services, unique ready lifecycle and installed classpath. Verify exact persisted record, current rights and workspace at use; if unavailable or stale refuse. Connect capture receipt, credits, captions, approved narration and qualified profile to canonical renderer; actual output MP4/VTT, decoded sync/credits/captions, private artifact, restart/rollback/revoke/no duplicate. Reuse existing 4/4 and previous passing mux/restart tests, no repeat test-only SPI. Close recorder and related tasks on original acceptance.
- Timeline uses existing CAS and revision authorities, exact source attachment, edit/undo/reopen/clock, storyboard and PXD-290 distinct exact-version review. Connect real Studio/SDK consumers and close individual originals before attempting all Studio.

### E — Currentness and owner/reviewer signing: finish a bounded real approval transaction

- Complete source changes A1/A3/C/D and needed operation/event source decisions before signing affected material. Freeze exact watched inputs and review actual diff, required definition inventories, predecessor and watched-child records. Use existing source acceptance mechanism. Shared auth-gateway leaf shared-services-auth-gateway and authentication-runtime composite: enumerate actual impacted PDP cells and exact dependent/watch closure from existing declarations; 53 subjects/212 cells denominator unchanged. Finish required semantic review/inventory, leaf before dependent composite, current records before affected decisions. No broad recurring audit of unaffected rows.
- Existing scripts/sign-shared-pdp-acceptance.mjs <surfaceId> <PDP-n> [--key-dir DIR] [--replace] and sign-shared-pdp-decision.mjs <decisionId> run only under authentic registered owner and distinct qualified reviewer custody after actual review. Do not copy keys into repo/chat/agent. Existing tool loads both private keys; use approved signing environment with genuine separately authorized participants; if separate custody prohibits co-location, implement/approve detached-signature assembly and verify same canonical payload under existing registry instead of violating custody. Inspect dry-run behavior in disposable clean checkout (it loads keys and temporarily handles evidence files); no dry-run against existing canonical evidence. Never regenerate enrolled keys or use fixture signatures to satisfy gate. If existing signing identities are unavailable, owner must formally enroll/rotate a genuinely independent qualified reviewer and valid owner key through existing registry process, not silently replace. Publish verified current signed records with actual source digest and retain historical evidence immutable.
- Source acceptance, deployed authorization, provider qualification and engineering task verification are distinct. If existing Build policy demands additional phase-wide acceptance, complete exact required obligations or obtain an explicit policy-owner-approved scoped private engineering-admission path that preserves formal statuses and original gates; no implicit bypass. User's ordinary delegation is not a private signature. Media P1 operations/events and P2 interfaces: owner-review exact intended feature contracts in same freeze, not another entire PDP campaign. Required authentic owner and reviewer action is not optional; the engineering team prepares the exact packet and proceeds with other permitted work until receipt exists.

### F — Restore integration host and complete provider qualification (not another repeated denial audit)

- Use one actual authorized JDK27/Gradle9.8.2 + Node/pnpm host; preflight docker context show, docker version, docker info and a bounded isolated postgres:16-alpine container before Gradle. Diagnose HTTP 500 via daemon/context/permission/resource state, operator repairs/restarts only authorized service; do not delete unrelated volumes/containers or alter global privileges. Cache locked RestAssured/Groovy/http dependencies and actual local Maven pins; online only through authorized repos, no stale or unpinned substitutions.
- Run exact Shared selector once environment is healthy: ./gradlew -PincludeIntegrationTests=true :shared-services:auth-gateway:runIntegration --tests 'com.ghatana.services.auth.AuthGatewayDurableAuditRuntimeIT.continuationRoutesRecheckCurrentMembershipAfterRevocation' --no-daemon --console=plain. This is the existing Testcontainers lane, unrun after Docker 500; no fabricated pass. Extend the actual real issuer cross-service test for A1–C, plus private signed admin command against actual deployment target (separate from test fixture). If Docker remains unavailable, move exact lane to authorized host with working Docker/Podman; an alternative real PostgreSQL harness requires explicit owner-approved equivalent coverage including migrations/isolation/restart, not silent skip or manual replacement for required selector.
- Existing Media DEV_ARTIFACT_ONLY is source-derived immutable pinned local repository, not release. Refresh affected Shared artifact(s) and consumer pins after accepted source; pack installDist and test source-free consumer; no sibling worktree links. Reuse exact cached Chromium/FFmpeg and existing selectors. Two disjoint active lanes: upstream authority + real DEV deployment; Media vertical slice + independent provider work. No full suite for every edit.
- Native STT: exact active Whisper tiny JNI/library/model and reference corpus; existing Whisper CLI/large-v3-turbo is not a substitute. Obtain lawful pinned JNI native library and model or explicit owner-approved alternative preserving original supported quality/capabilities; exercise real allocation/cancel/free, WER/CER and resource bounds. TTS: pinned Piper profile vs real Kokoro stock-voice smoke, resolve required profile and qualify actual licensed voices; do not silently substitute. Vision: reuse Florence real sidecar lifecycle evidence, qualify exact detector/geometry and independent labeled references; DI actual gateway, separate external processing consent/current region/retention/frame/ROI. Independent provider acquisition and native qualification proceed while signing/deployment proceeds. No more speculative consolidation; measure actual resource cleanup.
- gRPC 45 descriptors (15 grants/30 denials) are scope dispositions, not 45 working methods. Authorize intended methods only after actual contract/role/provider accepted, then real public success and negative behavior. Complete native V011/V016 outbox, event families, subscriber current scope, checkpoint/ACK/dedup/finality and CLI J24 after actual authority. Ghatana event bridge optional. Complete capture, speech, Vision, multimodal, animation/simulation, restoration, mixing, dubbing, multitrack, quality, Studio, review, delivery, offline, agents, retention using exact original map below. No new framework.

### G — Work selection, exits and anti-stall rule

First executable wave: A1/A2 token roundtrip; B1–B3 deployment operator action; E frozen exact review/signing; C source/native context and first canonical source; D concrete installed FILE owner; F real native/DB host. Execute independent source-ready work concurrently under existing authority, not serial entire upstream Discovery. Each owner action must name actual role, exact target/ref, inputs, command, expected nonsecret readback and successor. If no actual actor or authorized environment, mark external action unresolved and continue another useful slice; do not call it resolved. Stop at a **working capability**, not a newly introduced SPI or provisioning spec. On full original acceptance update remaining-work.json and REMAINING-WORK.md together. Do not modify formal denominator, old evidence, required original scopes or fake closures. Report exact original IDs closed, usable outputs, first failed boundary and next implementable step. Retain all 73 original tasks assigned exactly once below. All older dated instructions in the retained map and detailed source/path reference are subordinate to this current reset; do not re-run old work or reimplement completed D-14, provisioning, membership preference or FILE SPI.

### Exhaustive open-task ownership and execution map

The following seven groups partition all 73 OPEN rows exactly once (43 engineering + 30 journeys). IDs below have prefix `media.dev.`; J IDs refer to the existing journey tasks in remaining-work.json. Detailed existing task rows below provide exact source paths and original tests/exit; this map changes order and ownership, not obligations. Parallel groups may execute whenever their specific integration prerequisites are available.

- **A. Authority, project and browser — 12 rows:** `rights-and-policy`, `rights-aware-cache`, `project-timeline-engine`, `storyboard-and-shot-plan`, `web-host`, `versioned-review-and-approval`, `offline-reconnect`; journeys J-01, J-02, J-21, J-23, J-26.
- **B. Standalone host, events and public interfaces — 12 rows:** `transactional-event-outbox`, `public-events`, `stream-session-authority`, `service-observability`, `http-operation-parity`, `grpc-operation-parity`, `structured-cli`, `shared-engine-consolidation`, `cross-surface-integration-harness`; journeys J-20, J-24, J-27.
- **C. Capture, recorder and playable creative outputs — 15 rows:** `grpc-source-capture`, `camera-source-capture`, `recorder-mux-and-final-artifact`, `spatial-and-interactive-export`, `interactive-demo-player`, `audio-repair-and-comparison`, `foley-stems-mix-master`; journeys J-07, J-12, J-13, J-14, J-15, J-17, J-28, J-29.
- **D. Speech, vision, multimodal and provider quality — 15 rows:** `stt-model-and-quality`, `stt-streaming-and-caption`, `tts-model-and-rights`, `tts-streaming-and-finality`, `vision-model-and-geometry`, `vision-document-intelligence`, `multimodal-child-orchestration`, `multimodal-grounding-and-quality`, `load-and-quality-profiles`, `voice-workflow-ui`; journeys J-03, J-04, J-05, J-06, J-30.
- **E. Production Studio and creative editing — 14 rows:** `video-restoration-and-comparison`, `reference-guided-generation`, `tracked-region-reversible-edits`, `dubbing-and-translation`, `multitrack-composition-render`, `quality-comparison-and-optimization`, `production-studio-host`; journeys J-08, J-09, J-10, J-11, J-16, J-18, J-19.
- **F. Delivery and authorized delegation — 4 rows:** `delivery-export-destination-ack`, `authorized-agent-delegation`; journeys J-22, J-25.
- **G. Nonblocking retirement — 1 rows:** `historical-artifact-retirement`.

**Group A exit:** owner-authorized workspace and persisted project/head CAS, immutable ordered storyboard, real browser create/upload/resume/reopen, exact review revision, offline conflict and revoke/hold/erase. Work in Shared auth/public API, modules/infrastructure/security/cache, timeline, review, SDK offline-reconnect, UI and PostgreSQL/launcher. Real wrong-tenant/revocation/stale CAS and no post-erase disclosure; close each original row only when its defined surface passes.

**Group B exit:** standalone host without Ghatana event plane; real local outbox producer/consumer, bounded stream authority, metrics scrape/alert fire-clear, typed HTTP and 45 current gRPC descriptor grant/deny parity, source-free JSON CLI, common-engine ABI and 30 existing journey selectors with true output checks. No false async success. Use existing runtime-contracts, messaging, provider stores, launcher, monitoring, CLI, public SDK and integration-tests; prove restart, partition, duplicate and outage behavior at actual boundary.

**Group C exit:** real captured versioned media, narrated/captioned/credited recording, played repaired WAV and stem mix, decoded 2D/3D and supported spatial/interactive assets, real simulation results with unit/constraint/independent reference where required; browser/CLI/SDK actual readback as authored. Keep real camera on authorized capable host, gRPC capture from actual legal source, exact PTS and consent stop. Reuse verified engines; do not overclaim unsupported 360 or coordinates. J29 actual reconnect and bounded loss handling.

**Group D exit:** qualified STT WER/CER/latency and versioned transcript/corrected caption; lawful TTS decoded PCM and bounded streaming; Vision real labeled geometry/track/VFR and OCI resource limits; authorized DI frame/ROI via its public gateway; grounded child outputs/time alignment/uncertainty; catalog eligible profiles matching actual rights/health; held-out resource/quality profiles and hosted voice workflow. Close J03/J04/J05/J06/J30 only on real provider and correct outputs, including revoke/UNKNOWN and source/version correctness. Use existing speech/vision/intelligence services and shared engine; no separate OCR implementation.

**Group E exit:** real versioned video enhancement A/B, licensed conditioned generation, tracked reversible region edits, translation+dubbing with actual intelligible audio/timing, multitrack playable video/audio/caption/graphics master, bounded quality optimization with reference and undo, and usable Studio end-to-end project/preview/render/review. Use existing timeline, rendering, dubbing, audio-mixing, UI and provider SPI; J08–J11, J16, J18, J19 demonstrate these actual results. Connect Studio to the same backend authority, not an Explorer fixture.

**Group F exit:** exact immutable bytes delivered to an actual authorized destination with digest and authenticated ACK, safe lost-ACK recovery; all four existing agent tool handlers execute allowed real operation through canonical executor and return authoritative outcome; no unauthorized, duplicate or ambiguous re-dispatch. Use existing delivery adapter, PostgreSQL, adapters/agent-tools-media and runtime contracts; external destination must be genuinely authorized.

**Group G exit:** verified immutable archived copies and safe scoped retirement, no broken links/pins or loss of canonical source. No deletion before archive approval and readback.


### Provider, qualification and operator work — resolve actual inputs in parallel

| Requirement | Concrete disposition / execution |
|---|---|
| STT | Existing Whisper tiny profile requires exact weights/export/license and independent reference; locally present large-v3-turbo is not a substitute. Use existing prepare-wave2-reference-assets/check-whisper-onnx-export-manifest and scorer, acquire lawful exact candidate and corpus, run held-out WER/CER/latency, register output through actual job/stream authority. A profile change requires explicit original-contract disposition, not silent replacement. |
| TTS | Existing Kokoro-82M stock voice smoke is real 24 kHz PCM; use lawful exact approved profile, provenance/license and actual rights, remove test-only artifact metadata mirror by real PostgreSQL/S3 registration; actual synthesis/restart/finality and reviewed intelligibility. Clone/biometric profiles require authentic consent. |
| Vision + DI | Real local Florence tracking and browser overlay already passed; qualify exact detector/tracker/license, independent labeled VFR reference and actual OCI worker resource bounds. Media resolves frame/ROI/clock/rights; consume actual DI public gateway from its owner (repo tree has services/document-intelligence tooling; check owning contract, do not introduce Media OCR). Configure authorized client/egress, current retention and exact DI result readback; join STT/Vision/DI in real parent/child job and calibrated grounding; do not re-run unchanged local guard tests. |
| Simulation / animation / spatial | Already VERIFIED bounded engines; real animation, WebGL rig and simulation browsers/readback pass. Connect actual source/project/job/rights; qualify independently checkable coordinates, physical units/analytic references and independent scientific review where required. Finish supported 360/spatial/interactive viewer and governed destination receipt (J28). No additional renderer framework. |
| Creative and Studio | Execute on authorized timeline/rights: actual WAV A/B, stems/master, video enhancement, conditioned generation, reversible tracked edits, translation/dub, multitrack, bounded quality optimization, reviewer action and Studio real routes. Existing browser outputs/digest verification are reusable; qualify true source/model/reviewer/quality profile and bind canonical operation, not isolated Explorer-only fixture. |
| Delivery / agents / erasure | Use actual owner-controlled private destination first; genuine external destination approval where required. Fenced exact bytes/digest/ACK, all four agent handlers with current delegation rights and canonical job readback; real hold/revoke/all-copy erasure/restore inventory. Do not fabricate reviewer, recipient or rights approvals. |
| Historical hygiene | 42 pinned candidates/428,652,561 bytes remain subject to immutable off-main archival and verified readback; execute safe retirement separately. The unexpected root :memory:.ses was removed and ignore rules updated in cbaba1ba0; verify only if its behavior changes. Do not commit runtime/session state or delete unknown data. |

### Hard stopping rules and progress

Stop general audit/definition work unless a specific missing contract prevents the selected feature. Never stop the campaign merely because one positive path test passed; finish acceptance or identify one exact unresolved dependency and move to another productive slice. When original acceptance passes update remaining-work.json and human summary in same change; preserve 103 task IDs, 56 surfaces, 30 journeys, original acceptance and optional adapter. For a VERIFIED component with OPEN transitive prerequisites, reuse component tests and verify its integration only at dependent outcome; never treat this as full composed acceptance. Record concise current progress and existing test references, no additional ledger. Report verified delta, 30-journey delta, actual feature/output delivered, blocker owner with next action. At final engineering completion all 102 core tasks and 30 journeys meet original requirements, including supported profiles and negative behavior; release/production remains separately governed. No false closure and no new versioned framework.

## Detailed task-level implementation and acceptance (source/path reference; current execution and technical dispositions above supersede dated instructions)

Reviewed remote source: `a711ed17bb631754a1464fe6d40bac064030c79a`. The live JSON register and human task rows govern acceptance, not the dated batch counts. At this review the human register has 103 task headings, 73 OPEN, and the structured surface-delivery map reports 29 VERIFIED / 73 OPEN / 1 optional Data Cloud adapter; all 73 open IDs below were matched to both. The JSON register is >1 MiB and the remote contents read did not return its bytes, so the dependency comparison uses the Markdown predecessor rows; implementers must read the exact JSON task locally before editing. No task status is promoted here. The 469-leaf and 30 HTTP/44 gRPC roster counts are baseline projections; newer PXD-283/compiled RPC observations differ in scope. Do not force stale denominators or schedule a census merely to begin implementation.

**Binding development policy:** finish real features, not repeated audits. One original task, concrete missing behavior, one changed-source test, one real consumer result where required, one short current-state update. No new dated evidence packet, duplicated plan, framework, gtool run or approval cycle. Preserve authentic prior receipts and immutable source history; don't edit a historical hash to make it current. Neither a local fixture nor a NOT_ADMITTED response is a positive feature acceptance. Do not use release/production admission as an artificial start gate; do not waive explicit source/rights/quality/independent acceptance conditions.

### Unblock execution once, then ship

| Blocker | Decision and actual deliverable |
| --- | --- |
| Shared #242 workspace/identity | Cross-repository engineering is authorized for the exact public contract and installed artifact: continuation, principal/tenant/workspace membership, freshness, revoke, DENIED/UNAVAILABLE/UNKNOWN and verified host readback. Reuse Shared PolicyEngine and Media PostgreSQL source rights. Owner-controlled lawful local source and real development issuer are permitted within their genuine scopes; synthetic identity stays test/DEV_ONLY, never counterfeit workspace access or consent. |
| Independent Media installation | In settings.gradle.kts and existing dependency-policy config, add an explicit DEV_ARTIFACT_ONLY profile (name is a technical proposal adopted for implementation) using pinned public owner artifacts; keep DEV_SOURCE_COMPOSITE for contributor work, RELEASE_ARTIFACT_ONLY separate and fail-closed. Extract/publish only genuinely generic launcher-support/shared contracts from owning repo; no copied engine or product-internal import. Prove clean isolated installation with PostgreSQL/object store, Java/packed ESM/CJS/CLI/browser, no sibling paths, absent optional Ghatana adapters. Do not activate production or switch repo-boundary.json before real one-writer cutover/rollback. |
| Native outbox and public events | Existing native PostgreSQL event writer/readback is core. Resolve V011/V016 migration/table ownership, operation-aware artifact output manifests, native claim, lease, cursor, dedup and effect receipt. Ghatana Event Plane bridge and Data Cloud are optional, default-off and independently admitted. Existing public-event semantics cannot be removed; optional bridge failure never blocks local product. |
| Qualified models/rights/references | Use existing source-selected models; lawful English/Nepali Common Voice v27 pathway, no FLEURS/Hindi scope expansion. Named input owner supplies model/license/export hashes, genuine voice/biometric consent where required, source/use rights, reference gold, reviewer and host. Original owned/generated media suffices for deterministic algorithms/control tests where the existing acceptance permits, not human consent, model quality or external qualification. DI alone owns generic OCR; Media owns frame/ROI/PTS and consumes public DI v1. |
| Recorder/transport/delivery finality | PXD-288 durable pre-mux claim through existing host job authority, exact source/version/render fingerprint, persisted UNKNOWN before effect, actual decode/mux, artifact commit, receipt/readback and no duplicate effect. Do not create a client-only second claim store. |
| Environment and slow tests | One preflight per host: JDK 27/Gradle wrapper, Node/pnpm/Rust, writable reusable GRADLE_USER_HOME, FFmpeg/ffprobe, Docker, loopback, isolated PostgreSQL/S3 and dev issuer. Resolve missing dependencies once; use approved local host rather than retry EPERM/read-only cache. Use FOCUSED source composite and exact selectors, single Gradle invocation per shared closure, incremental cache, batch same-module selectors. FULL only if affected graph needs it or final integrated milestone. No blanket --rerun-tasks. |
| Register and stale plan | Fix structured-CLI Markdown Where placement (within first seven lines of task heading, matching JSON), compact transactional-event-outbox progress to <=1500 characters and preserve historical evidence. Run tests/media-development-work-register.test.mjs once after edit; do not weaken assertions. Historical J24 manifest is not current for changed J02 test; replace only an affected current-result reference after necessary test, never rerun the suite to freshen unrelated hashes. |
| Cleanup | Existing hygiene plan is parallel work. Retain canonical authored definitions, migrations, public ABI and protected 42 artifacts until real immutable archive and restore; remove proven dead code/derived duplicate snapshots only with reference/consumer checks. No bulk cleanup blocking feature development. |

### Work selection and stopping rules

- Work from one OPEN row and its actual acceptance. Read current code/test and last delta only. Select the smallest missing acceptance behavior; change code or obtain the actual missing input. A change that just adds a report, audit, hash or validator with no missing behavior does not count as feature progress.
- J02, J24, J20, J14/J15 are the first completion candidates; reuse their current positive local results. In particular the 2026-11-30 MediaDevSimulationIT SDK-to-real-host J14/J15 results are already recorded; do not rebuild or rerun that unchanged integration merely because the prior plan told you to.
- Use a rolling queue of ready tasks; batches below are target delivery groups, not global barriers. Start dependent code and fault tests when safe even if full acceptance needs a later external input. A task with absent genuine authority cannot promote; route the exact missing input to its owner and immediately take the next ready task. No second consecutive audit-only pass.
- Target 10–12 meaningful bounded implementation/acceptance work items per session, not 10–12 invented completions. Two or three disjoint implementers plus one integration owner at most initially; one writer per source/migration/contract and isolated worktrees/stores. Reuse same real host/test fixture across journeys when safe. Review task-specific diffs and adverse cases, not entire repo.
- Budget guidance: about 75% implementation/integration, 20% focused verification, 5% register/coordination, adjusted for genuine security/scientific quality work. Stop repeating a passing deterministic test absent changed transitive inputs; volatile real effects must be verified on actual host. If two attempts fail for identical environment/authority reason, resolve that input or switch task; no third blind rerun.
- One concise task update: ID, actual user-visible behavior, changed source, focused test result or reused valid reference, remaining exact blocker/owner, state. When original acceptance passes, immediately mark VERIFIED in original register and regenerate necessary counts from rows. Separate usable DEV_ONLY scope from full integrated acceptance. Do not add another ledger or fabricate closure, external credentials or independent review.
- Finish all 102 core rows and all 30 genuine journeys. Keep optional Data Cloud adapter deferred per owner decision, release/cutover/formal lifecycle separately tracked. Do not infer complete capability coverage from task counts alone.

### Batch 1 — Finish the nearly working headless journeys and common foundations (12 task IDs)

One actual local Media host, source-free CLI/SDK, immutable artifacts, native job/readback and a usable browser slice. Obtain real owner rights and identity in parallel; do not wait on production deployment.

| Existing task ID (prefix `media.dev.`) | Where | Implementation and exit |
| --- | --- | --- |
| `media.dev.rights-and-policy` | modules/infrastructure/security; providers/aws-postgresql; launcher; Shared #242 | Implement/consume Shared-owned verified workspace membership, freshness and continuation. Bind immutable source version, purpose, rights and consent at admission, effect, replay and disclosure. Positive owner-controlled source; wrong tenant, revoked and unavailable produce zero effect. |
| `media.dev.web-host` | libs/audio-video-ui/src/screens; libs/audio-video-client; launcher | Extend existing typed host actions on one authenticated browser shell, beginning J02/J01. Wire actual state and all applicable 47 screens incrementally; no fixture success or route invention. Keyboard/a11y, wrong scope and actual host E2E. |
| `media.dev.outcome-resumable-artifact-intake` | integration-tests; ArtifactIntakeScreen; SDK | Reuse PXD-257/286 and passing MP4/chunk and completion restart selectors; complete hosted J02 with genuinely authorized source, same opaque artifact/version on replay, exact stored bytes/digest/probe and rejection without mutation. Preserve 2 GiB new/resume and 1 TiB historical readback. |
| `media.dev.structured-cli` | libs/audio-video-client/src/cli.ts; libs/media-experience-simulation/src/cli.ts | Finish existing admitted operations, PXD-245 batch and source-bound capture/recorder contract if applicable. Do not reimplement parser, invent recording.integrate command, or admit production channel. Installed ABI, true finality and sanitized typed failures. |
| `media.dev.outcome-structured-command-batch` | integration-tests; libs/audio-video-client/src/dev-batch.ts | Reuse 12/12 unit and prior MediaDevStructuredCliBatchIT. Extend the one built CLI/host run to actual final artifact bytes/hash and job/source identity, required cross-channel equivalence, same-request UNKNOWN/restart reconciliation and genuine authorized effect. |
| `media.dev.outcome-durable-job-recovery` | integration-tests/MediaDevJobRestartRecoveryIT (class); launcher; providers/aws-postgresql | Reuse PXD-256/269/283 kill-boundary coverage. Complete authorized recovery with persisted private provider receipt, pre-dispatch fence and atomic artifact/job/outbox finality; UNKNOWN remains UNKNOWN if current authorization absent. No redispatch. |
| `media.dev.outcome-scientific-simulation` | modules/production/simulation; integration-tests/MediaDevSimulationIT (class) | The public-SDK-to-host Newton selector already passed 2026-11-30. Obtain genuine source/job rights and independent scientific review of exact analytic values/units and limitations; run only missing required channel/reference checks. |
| `media.dev.outcome-validated-simulation-pass` | modules/production/simulation; integration-tests/MediaDevSimulationIT (class) | Reuse already passing constrained-spring SDK-to-host run; bind missing channel/authority and qualified validation where required. Confirm constraint violation abstains, exact result/version, no invented measurement. |
| `media.dev.transactional-event-outbox` | providers/aws-postgresql; modules/infrastructure/messaging; launcher | Reconcile V011/V016 table/migration ownership and single writer. Finish operation-aware producer manifests/readback including artifact-backed outputs, stream-open and native consumer effect/dedup/lease/cursor. Separate committed event, consumer effect, external bridge ACK and job finality. |
| `media.dev.rights-aware-cache` | modules/infrastructure/cache; runtime-contracts | Scope by tenant/actor/source version/purpose/policy/model, revalidate on replay/read, invalidate at revocation, bound eviction/stampede and deny stale cached results during outage. |
| `media.dev.service-observability` | audio-video-observability; launcher; monitoring | Use existing real /metrics and rules, measure actual queue/UNKNOWN/errors/provider quality and alert fire/clear with no content/secret leakage. Run qualified c1/c16/c64 only on actual required host. |
| `media.dev.outcome-provider-outage-safe-path` | integration-tests; launcher | Prove real unavailable provider behavior, explicitly eligible alternative only, no silent fallback/retry after UNKNOWN, exact durable readback; use existing outage fixtures for adverse control coverage. |

### Batch 2 — Project workspace and public interfaces (13 task IDs)

A usable versioned project/editor and native event consumers, with public contracts bound to real actions.

| Existing task ID (prefix `media.dev.`) | Where | Implementation and exit |
| --- | --- | --- |
| `media.dev.public-events` | runtime-contracts; modules/infrastructure/messaging; providers/aws-postgresql | Consume canonical local outbox/feed with stable event identity, authenticated cursor, redaction, replay/order tests; optional external bridge does not gate local delivery. |
| `media.dev.http-operation-parity` | launcher; contracts/openapi/media.yaml; libs/audio-video-client | Bind declared HTTP operations to actual handler/auth/error/readback semantics; use compiled current roster, no fictional routes. |
| `media.dev.grpc-operation-parity` | launcher; runtime-contracts; modules/speech; modules/vision | Compare actual compiled descriptors to exact grant/deny matrix, verify supported calls and fail-closed unknowns; proposal-only OCR remains distinct. Do not force stale counts. |
| `media.dev.shared-engine-consolidation` | libs/java/common; modules/speech; modules/intelligence; modules/vision | Reuse existing shared engine/broker ports; migrate duplicate callers and close native resource lifecycle. Installed public artifact ABI, cancellation and four-service auth. |
| `media.dev.stream-session-authority` | runtime-contracts; launcher; providers/aws-postgresql | Persist source identity, clock epoch, lease, cursor/ACK and revocation at session transition. Exact resume, gap/reorder, backpressure, EOS/abort/restart and supported load. |
| `media.dev.project-timeline-engine` | modules/production/timeline; providers/aws-postgresql; launcher; UI | Extend existing isolated DEV_ONLY store and canonical project-head CAS, not second store; exact edit/restore/undo revisions, source-version clock and conflicts. Preserve V030 test-only until actual migration ownership. |
| `media.dev.storyboard-and-shot-plan` | modules/production/timeline; providers/aws-postgresql | Bind versioned SceneGraph resolver to authorized project head and ordered shots/source revisions; stale revisions reject. Real storyboard readback; no fictional render readiness. |
| `media.dev.versioned-review-and-approval` | modules/production/review; providers/aws-postgresql | Bind reviewer authority to exact immutable revision/source snapshot; preserve superseded decisions but invalidate active approval on edit/revoke. Actual reviewer; wrong role and race tests. |
| `media.dev.offline-reconnect` | libs/audio-video-client/src/offline-reconnect.ts; launcher; timeline | Use bounded encrypted per-tenant queue, original request ID and expected revision, fresh rights plus CAS/receipt on reconnect; no replay after revoke, surface conflicts. |
| `media.dev.outcome-first-use-project` | web host; timeline; integration-tests | Actual owner signs in/selects eligible workspace, creates and reopens durable project with exact revision; no caller-minted workspace membership. |
| `media.dev.outcome-version-specific-review` | review; web host; integration-tests | Real reviewer approves revision A; edit B does not inherit approval; unauthorized reviewer rejected, persisted readback survives restart. |
| `media.dev.outcome-offline-conflict-reconnect` | SDK; web host; integration-tests | Two sessions edit same head, one offline; reconnect produces real conflict resolution, no duplicates, rights checked on replay. |
| `media.dev.cross-surface-integration-harness` | integration-tests; modules/integration-tests; tests/journey-selectors.test.mjs | Reuse 30 runnable selectors; add only missing real end-to-end consumer assertions when implementing the owning journey. No extra harness/evidence framework or bulk rerun; aggregate at final affected milestone. |

### Batch 3 — Capture, playable creative libraries and composition (15 task IDs)

Real recovered streams, decodable recording, repaired/mixed audio, animations and one multitrack master.

| Existing task ID (prefix `media.dev.`) | Where | Implementation and exit |
| --- | --- | --- |
| `media.dev.grpc-source-capture` | modules/audio-streaming; modules/video-streaming; runtime-contracts | Wire canonical authenticated source/version/cursor/clock/revoke into existing capture adapters; reuse 77/77 focused results; test actual transport bytes, ACK loss, reconnect, EOS, deny zero bytes. |
| `media.dev.camera-source-capture` | libs/audio-video-client/src/camera-capture-adapter.ts; modules/video-streaming | Real device with consent and correct PTS/epoch, track lifecycle, device switch/revoke and no frames after stop. |
| `media.dev.recorder-mux-and-final-artifact` | recorder-orchestrator.ts; modules/production/rendering; launcher | Implement PXD-288 pre-mux durable claim through existing MediaDevRequestLedger/owner job authority, not another client claim store; qualified mux, captions/narration/credits, decode/probe, commit and exact replay after ACK loss. |
| `media.dev.outcome-live-session-recovery` | capture/session host; integration-tests | Kill/disconnect actual stream, recover correct cursor/epoch and playable media; consent revoke stops output, no duplicate frames. |
| `media.dev.audio-repair-and-comparison` | modules/production/audio-mixing; timeline | Reuse AudioRepairComparison; deliver decoded repaired WAV and comparison/undo bound to exact source revision, SNR/clip/phase and silence/bounds tests. |
| `media.dev.outcome-audio-restoration` | audio-mixing; public consumer; integration-tests | Repair owned noisy input, play original and final bytes, verify metric/reference and restore source without mutation. |
| `media.dev.foley-stems-mix-master` | modules/production/audio-mixing | Reuse PcmStemMixer; actual timed owned stems, gain/pan/limiter/peak distinction and decodable WAV/master; reject unbounded inputs. |
| `media.dev.outcome-music-effects-master` | audio-mixing; integration-tests | Render actual music/effects master with synchronized stems, no clipping, playback and rights/provenance. |
| `media.dev.spatial-and-interactive-export` | modules/production/spatial; rendering | Reuse SpatialRigEngine; actual supported GLB/spatial/360 export with axis, orientation, timestamps and format fidelity; do not advertise unsupported modes. |
| `media.dev.interactive-demo-player` | libs/audio-video-ui/src/player; web host | Bind real artifacts and versioned branching/seek, captions/accessibility and asset rights; no fake live interaction. |
| `media.dev.outcome-spatial-interactive-delivery` | spatial; player; integration-tests | Open decoded actual supported spatial/interactive artifact in real viewer; orientation/branch/seek and unavailable asset behavior. |
| `media.dev.outcome-two-dimensional-animation` | modules/production/animation; public consumer | Reuse AnimationRenderer; generate PNG/GIF from real authored animation and decode output/timing, source version, bounds and cancellation. |
| `media.dev.outcome-three-dimensional-animation` | modules/production/animation; spatial; public consumer | Generate and reopen actual supported 3D animation/GLB, verify transforms/interpolation/coordinates, exact supported limits. |
| `media.dev.multitrack-composition-render` | modules/production/rendering; timeline; launcher | Reuse MultitrackRenderPlanner then implement real bounded frame/audio/caption rendering and mux, immutable manifest, job fence, decode and A/V sync. |
| `media.dev.outcome-multitrack-finished-master` | rendering; Studio consumer; integration-tests | Render actual project revision with video/audio/captions, independently play/probe, exact source/version and cancellation/restart. |

### Batch 4 — Lawful speech, vision and grounded multimodal (15 task IDs)

One qualified positive provider/profile at a time. Install verified inputs concurrently; no false qualification from control fixtures.

| Existing task ID (prefix `media.dev.`) | Where | Implementation and exit |
| --- | --- | --- |
| `media.dev.stt-model-and-quality` | modules/speech/stt-service; libs/java/common | Pin lawful Whisper/export and English/Nepali Common Voice v27 reference inputs; actual decode/transcribe and held-out WER/CER/latency, rights and model pin rejection. |
| `media.dev.stt-streaming-and-caption` | modules/speech/stt-service; MediaCaptionRuntime; providers/aws-postgresql | Bind stream partial/final, immutable transcript and corrected caption parent/version, rational timing and lost ACK/revoke/restart. |
| `media.dev.tts-model-and-rights` | modules/speech/tts-service; libs/java/common | Pin lawful Piper/profile/phonemizer and voice consent where applicable; actual PCM, duration and qualified reference quality, deny unadmitted voice or cloning. |
| `media.dev.tts-streaming-and-finality` | modules/speech/tts-service; launcher | Bound synthesis/stream, exact artifact commit/readback, cancellation and zero output on revoke; real bytes and c1/c16/c64 on named host. |
| `media.dev.vision-model-and-geometry` | modules/vision/vision-service | Use lawful pinned detector/tracker, authorized source version/ROI/PTS and qualified OCI decoder; real held-out boxes/tracks, VFR and resource/timeout tests. |
| `media.dev.vision-document-intelligence` | MediaRuntimeSceneTextSource; DI public client; launcher | Implement authorized video frame/ROI resolver and call DI v1 public gateway with real worker; preserve exact geometry/text/provenance, no second OCR implementation. |
| `media.dev.multimodal-child-orchestration` | modules/intelligence/multimodal-service; launcher | Persist parent/child exact source, rights, deadline and attempt identities; use admitted children, reconcile UNKNOWN without duplicate effects; no parent success on missing required child. |
| `media.dev.multimodal-grounding-and-quality` | modules/intelligence/multimodal-service | Align source clocks/evidence/geometry and conflict/uncertainty; compare against independent references and abstain when insufficient. |
| `media.dev.load-and-quality-profiles` | benchmarks; provider modules; observability | Execute representative lawful held-out workloads on named host with real resource, concurrency, latency and quality bounds; no repeated baseline without changed inputs. |
| `media.dev.voice-workflow-ui` | modules/intelligence/ai-voice; libs/audio-video-ui; web host | Hosted model/voice eligibility, consent, real playback and typed unavailable/cancel/UNKNOWN states; keyboard and responsive tests. |
| `media.dev.outcome-transcript-to-reviewed-captions` | speech; caption UI; integration-tests | Real lawful audio to immutable timed transcript, reviewed/corrected caption export and exact lineage; actual reviewer when required. |
| `media.dev.outcome-authorized-voice-synthesis` | TTS; voice UI; integration-tests | Authorized voice synthesizes playable bytes with exact profile and rights, missing/revoked voice rejected. |
| `media.dev.outcome-vision-detection-and-tracking` | Vision; integration-tests | Actual owned VFR video, labeled geometry/track comparison and original PTS/ROI readback, qualified worker. |
| `media.dev.outcome-grounded-cross-modal-result` | multimodal; integration-tests | Actual admitted child outputs support one grounded result; conflicting/absent child yields typed uncertainty. |
| `media.dev.outcome-eligible-provider-catalog` | MediaDevProviderCatalog; UI; integration-tests | Catalog matches real model/license/voice/host health and current rights; unavailable is honest, no fake readiness. |

### Batch 5 — Production Studio, reversible edits and creative outcomes (12 task IDs)

A real browser Studio edits, previews, renders and compares immutable media; generation and translation only through lawful qualified providers.

| Existing task ID (prefix `media.dev.`) | Where | Implementation and exit |
| --- | --- | --- |
| `media.dev.video-restoration-and-comparison` | modules/production/rendering; Vision | Real versioned enhanced frame/video output, reference/perceptual/PSNR where meaningful, no unsupported quality claims; preserve original. |
| `media.dev.reference-guided-generation` | modules/production/timeline; rendering; provider SPI | Use existing ReferenceGuidedScenePlanner plus selected lawful generation adapter; bind seed, source/reference rights, continuity and generated artifact; no silent fallback. |
| `media.dev.tracked-region-reversible-edits` | modules/production/rendering; timeline; Vision | Reuse ReversibleRegionEditEngine with actual mask/track and VFR; persist exact edits and inverse, byte/metadata readback, stale conflict. |
| `media.dev.dubbing-and-translation` | modules/production/dubbing; speech modules | Authorized STT/translation/TTS and aligned word/segment timing, intelligible real dubbed audio/video and caption/credits; no unauthorized voice clone. |
| `media.dev.quality-comparison-and-optimization` | modules/production/rendering; timeline | Execute bounded optimization against real reference and resource budget; persist metrics, select best eligible version, reversible rollback. |
| `media.dev.production-studio-host` | libs/audio-video-ui; launcher; timeline; rendering; review | Connect existing renderer to durable project and actual operations, real preview/render/master, review/export state and accessibility; finish remaining applicable screen actions. |
| `media.dev.outcome-video-enhancement` | rendering; integration-tests | Real enhanced playable video, original/reference comparison and exact output identity. |
| `media.dev.outcome-brief-to-reviewed-media` | storyboard; Studio; integration-tests | Brief -> versioned shots/project -> actual rendered media -> authorized revision review. |
| `media.dev.outcome-reference-continuity` | generation; integration-tests | Generate lawful multi-shot sequence, measure/reference continuity on actual output, explicit unsupported or rejected inputs. |
| `media.dev.outcome-reversible-tracked-edit` | timeline; Vision; Studio; integration-tests | Apply tracked edit to exact video source; play output, undo and verify original identity/bytes, stale conflict. |
| `media.dev.outcome-translated-dubbed-video` | dubbing; Studio; integration-tests | Real rights-cleared translated/dubbed video, captions and A/V timing; qualified intelligibility and attribution. |
| `media.dev.outcome-bounded-quality-improvement` | quality; Studio; integration-tests | Actual baseline and improved artifact, measured bounded objective/resource usage, preserved original and rollback. |

### Batch 6 — Durable delivery, authorized agents and retention (5 task IDs)

Real recipients and agent operations with exact finality; finish lifecycle of source data without running gtool.

| Existing task ID (prefix `media.dev.`) | Where | Implementation and exit |
| --- | --- | --- |
| `media.dev.authorized-agent-delegation` | adapters/agent-tools-media; launcher; runtime-contracts | Bind four real tool handlers to canonical Media executor, verified delegating actor/rights, exclusive durable claim and UNKNOWN reconciliation; no duplicate effect or bypass. |
| `media.dev.delivery-export-destination-ack` | modules/production/delivery; providers/aws-postgresql | Wire real authenticated FencedDestinationPort with destination identity, digest, receipt/readback; distinguish accepted transport from delivery, replay exact request. |
| `media.dev.outcome-acknowledged-delivery` | delivery; Studio; integration-tests | Actual recipient gets exact bytes, digest and authenticated ACK; lost ACK recovers without second delivery. |
| `media.dev.outcome-authorized-agent-outcome` | Tools adapter; integration-tests | Real authorized tool invokes supported operation and returns terminal readback; wrong tenant/revoke/UNKNOWN no extra effect. |
| `media.dev.outcome-retention-and-erasure` | providers/aws-postgresql; security; integration-tests | Actual eligible owned artifact revoke/hold/erase across store, derived outputs/cache and disclosure; preserve legal hold, no false erase receipt. |

### Parallel cleanup — Parallel hygiene (never a feature prerequisite) (1 task IDs)

Remove proven obsolete code/derived content and retire protected history only with actual preservation.

| Existing task ID (prefix `media.dev.`) | Where | Implementation and exit |
| --- | --- | --- |
| `media.dev.historical-artifact-retirement` | docs/implementation; docs/REPOSITORY-HYGIENE.md; historical-content-preservation.json | Retire stale unreferenced active instructions and reproducible outputs in small commits. Keep 42 pinned artifacts until independently immutable external archive restore and ref verification; no broad deletion, history rewrite, migration or ABI loss. |

## Working-result milestones and acceptance

1. **Reusable creative library:** Actual decoder-readable PNG/GIF, WAV, GLB and bounded scientific simulation results via existing engines and isolated consumer. Validate source versions, units, output digests, format/memory limits, invalid/unknown/revoked cases. Not a hosted Studio or a qualified real-world measurement.
2. **Real headless Media:** Authenticated DEV_ONLY host and ESM/CJS SDK/CLI upload, signed scan, range read, inspect, jobs/status/cancel, durable Postgres+object store and restart. Show exact result, not request acceptance as success.
3. **Actual recorded video:** Use existing browser/desktop/mobile/terminal/API/file/camera/gRPC capture, rights and frame clocks, narration/VTT/TTML, pinned real FFmpeg mux, independently decode playable output and register immutable artifact. No synthetic Explorer screen accepted as actual recording.
4. **Real project and Studio:** Bind selected ProjectRevision/Timeline semantics to single CAS store; browser create/open/edit/undo and conflict; real preview/render/master, versioned review, keyboard/a11y; human approval only when issued by actual owner.
5. **Lawful modalities:** STT/TTS/Vision/DI/multimodal only use real lawful selected models/voice/reference, installed DI client/worker, exact source/PTS/rights and independent quality on named host. Keep unadmitted providers honest while other work proceeds.
6. **Delivery and final integration:** Real authorized recipient checksum/ACK and replay/readback; Tools delegation to canonical Media, privacy/retention; all 30 applicable journeys under real source-free consumer positive, wrong tenant/revoke, timeout/UNKNOWN and restart.

**Complete a feature only when:** one stable public caller returns a verifiable real output, every exact authored input/permission/error/finality/version is implemented, denial/retry/restart/resource tests pass, and its permanent surface README says what works and what remains genuinely unqualified. No class-only or mock-only success.

## No-rerun and resource efficiency

Use the already implemented `scripts/local-test-pass-cache.mjs` and `scripts/check-media-surface-delivery.mjs --affected=<base-commit>`; **do not create another cache**. Fingerprints must include transitive source/contracts/tests/fixtures, package locks, toolchain/OS/arch, real provider/host/source version and command. Only matching deterministic PASS may be reused; missing/failed/skipped/volatile/live external behavior must execute its targeted check. Default Gradle/pnpm/Rust incremental builds, never blanket `--rerun-tasks` or every 56 surface every edit. Run changed unit, changed installed consumer, then one relevant real Jxx scenario. Update the original task status only after its existing acceptance actually passes.

## Nine executable surface-area plans

### Playable creative preview libraries

**Owners:** `modules/production/animation`, `modules/production/audio-mixing`, `modules/production/simulation`, `modules/production/spatial`, `libs/audio-video-ui/src/player`, `modules/production/rendering`.

**Immediately usable output:** One documented, runnable local consumer produces decoded PNG/GIF frame animation, valid WAV from original PCM, supported GLB and numeric simulation output; all labeled as local preview, not a hosted Media product.

**Integrated development exit:** Bind exact artifact/project source versions and registered output lineage. Complete J07/J12/J13/J14/J15/J17/J28 at their real stated scopes without invented quality or scientific measurements.

**Open task IDs (original register only):** `audio-repair-and-comparison`, `foley-stems-mix-master`, `spatial-and-interactive-export`, `interactive-demo-player`, `outcome-audio-restoration`, `outcome-two-dimensional-animation`, `outcome-three-dimensional-animation`, `outcome-scientific-simulation`, `outcome-validated-simulation-pass`, `outcome-music-effects-master`, `outcome-spatial-interactive-delivery`.

**Affected test selectors:** `./gradlew :services:media:modules:production:animation:test :services:media:modules:production:simulation:test :services:media:modules:production:spatial:test :services:media:modules:production:audio-mixing:test` / `pnpm --filter @audio-video/ui exec vitest run src/player/interactiveDemoPlayer.test.ts`. Run only those whose transitive inputs changed; preserve prior verified passes.

### Usable headless artifact and job API

**Owners:** `launcher/src/main/java/com/ghatana/media/launcher/MediaHttpHandler.java`, `runtime-contracts`, `providers/aws-postgresql`, `modules/infrastructure/messaging`, `modules/infrastructure/cache`, `audio-video-observability`, `libs/audio-video-client/src/cli.ts`, `integration-tests`, `libs/audio-video-client/src/operations.ts`, `libs/audio-video-client/src/canonical-operations.ts`.

**Immediately usable output:** Authenticated development-host workflow: begin upload -> send chunks -> complete -> inspect immutable artifact -> submit supported processing job -> poll/read canonical outcome -> restart and read back the same state; CLI exposes real supported commands.

**Integrated development exit:** J02/J20/J24/J27 complete with real installed source-free client, PostgreSQL/object storage, source policy, cancellation/UNKNOWN, Event Plane outbox when used, crash recovery and no duplicate effects.

**Open task IDs (original register only):** `transactional-event-outbox`, `rights-aware-cache`, `rights-and-policy`, `service-observability`, `http-operation-parity`, `structured-cli`, `public-events`, `cross-surface-integration-harness`, `outcome-resumable-artifact-intake`, `outcome-durable-job-recovery`, `outcome-structured-command-batch`, `outcome-provider-outage-safe-path`.

**Affected test selectors:** `./gradlew :services:media:integration-tests:test --tests com.ghatana.media.integration.MediaLauncherArtifactIntakeRestartIT` / `pnpm --filter @audio-video/client exec vitest run src/operations.test.ts src/cli.test.ts`. Run only those whose transitive inputs changed; preserve prior verified passes.

### Project, timeline, review and usable browser shell

**Owners:** `modules/production/timeline`, `modules/production/review`, `providers/aws-postgresql/src/main/java/com/ghatana/media/provider/aws/PostgresqlProjectTimelineStore.java`, `libs/audio-video-ui/src/screens`, `libs/audio-video-client/src/offline-reconnect.ts`, `runtime-contracts`.

**Immediately usable output:** A development-host browser can create a tenant-scoped owner project, persist an exact timeline revision, reopen it, display durable artifacts and job progress, and recover an edit conflict. No false shared-workspace or human-approval claims.

**Integrated development exit:** J01/J21/J23 complete after public Shared identity/workspace membership, a durable one-writer project/review CAS, authentic reviewer authority, offline key custody and installed host/browser tests.

**Open task IDs (original register only):** `web-host`, `project-timeline-engine`, `storyboard-and-shot-plan`, `versioned-review-and-approval`, `offline-reconnect`, `outcome-first-use-project`, `outcome-version-specific-review`, `outcome-offline-conflict-reconnect`.

**Affected test selectors:** `./gradlew :services:media:modules:production:timeline:test :services:media:modules:production:review:test` / `pnpm --filter @audio-video/ui exec vitest run src/screens/FirstUseProjectScreen.test.ts src/screens/ArtifactIntakeScreen.test.ts src/screens/JobRecoveryScreen.test.ts`. Run only those whose transitive inputs changed; preserve prior verified passes.

### Actual capture, live streams and playable narrated recording

**Owners:** `libs/audio-video-client/src/recorder-orchestrator.ts`, `libs/audio-video-client/src/scene-captions.ts`, `libs/audio-video-client/src/camera-capture-adapter.ts`, `modules/audio-streaming`, `modules/video-streaming`, `modules/vision/vision-service/src/main/java/com/ghatana/audio/video/vision/video/VideoFrameExtractor.java`, `modules/production/rendering`.

**Immediately usable output:** A source-authorized recording from browser/file/terminal/desktop/camera or gRPC yields actual frame bytes, approved narration, timed VTT/TTML, a decoder-playable media file and inspectable immutable source lineage.

**Integrated development exit:** Recorder and J29 complete with canonical stream lease/cursor/PTS, permission revocation, actual host transport, bounded source failure/reconnect and persisted registered output version.

**Open task IDs (original register only):** `stream-session-authority`, `grpc-source-capture`, `camera-source-capture`, `recorder-mux-and-final-artifact`, `outcome-live-session-recovery`.

**Affected test selectors:** `pnpm --filter @audio-video/client exec vitest run src/recorder-orchestrator.test.ts src/camera-capture-adapter.test.ts src/scene-captions.test.ts` / `./gradlew :services:media:modules:audio-streaming:test :services:media:modules:video-streaming:test`. Run only those whose transitive inputs changed; preserve prior verified passes.

### Real speech, captions, voice and translation

**Owners:** `modules/speech/stt-service`, `modules/speech/tts-service`, `libs/java/common/src/main/java/com/ghatana/media/stt`, `libs/java/common/src/main/java/com/ghatana/media/tts`, `modules/intelligence/ai-voice/libs/ai-voice-ui-react`, `modules/production/dubbing`, `launcher/src/main/java/com/ghatana/media/launcher/MediaCaptionRuntime.java`.

**Immediately usable output:** A source-free client can transcribe lawful supported audio into an immutable transcript/caption version and synthesize actual playable lawful voice output; missing profile/rights is typed NOT_ADMITTED.

**Integrated development exit:** J03/J04/J16 complete with verified model/license/export lineage, independent reference gold, source/word clock, consent and revocation, gRPC streaming, durable job/result restart and accurate language quality.

**Open task IDs (original register only):** `shared-engine-consolidation`, `stt-model-and-quality`, `stt-streaming-and-caption`, `tts-model-and-rights`, `tts-streaming-and-finality`, `voice-workflow-ui`, `dubbing-and-translation`, `outcome-transcript-to-reviewed-captions`, `outcome-authorized-voice-synthesis`, `outcome-translated-dubbed-video`.

**Affected test selectors:** `./gradlew :services:media:modules:speech:stt-service:test` / `./gradlew :services:media:modules:speech:tts-service:test`. Run only those whose transitive inputs changed; preserve prior verified passes.

### Source-grounded Vision, DI OCR and multimodal

**Owners:** `modules/vision/vision-service`, `modules/intelligence/multimodal-service`, `modules/video-streaming`, `launcher`, `libs/audio-video-client/src/authorized-scene-text.ts`, `runtime-contracts`.

**Immediately usable output:** Qualified still-image/ROI analysis and DI OCR return real typed boxes/text/provenance; a grounded multimodal request uses admitted child results and source clocks, not guessed fusion.

**Integrated development exit:** J05/J06/J30 complete with selected detector/DI worker, rights-cleared gold, actual video-frame timebase, precise child/parent attempt receipts, capacity and request-scoped identity, UNKNOWN under fault.

**Open task IDs (original register only):** `grpc-operation-parity`, `vision-model-and-geometry`, `vision-document-intelligence`, `multimodal-child-orchestration`, `multimodal-grounding-and-quality`, `load-and-quality-profiles`, `outcome-vision-detection-and-tracking`, `outcome-grounded-cross-modal-result`, `outcome-eligible-provider-catalog`.

**Affected test selectors:** `./gradlew :services:media:modules:vision:vision-service:test` / `./gradlew :services:media:modules:intelligence:multimodal-service:test`. Run only those whose transitive inputs changed; preserve prior verified passes.

### Production Studio and real video composition

**Owners:** `modules/production/timeline`, `modules/production/rendering`, `modules/production/review`, `libs/audio-video-ui/src/screens`, `libs/audio-video-ui/src/player`, `launcher`.

**Immediately usable output:** A developer-host Studio edits an exact project revision, previews supported tracked region/video/audio effects, renders a playable master and shows source-bound quality/review state without fixture success.

**Integrated development exit:** J08/J09/J10/J11/J18/J19 complete with real clip/frame/audio/caption/color mux output, immutable timeline/render/undo, reference-conditioned generation only when lawful and aligned references, durable readback and version-specific review.

**Open task IDs (original register only):** `video-restoration-and-comparison`, `reference-guided-generation`, `tracked-region-reversible-edits`, `multitrack-composition-render`, `quality-comparison-and-optimization`, `production-studio-host`, `outcome-video-enhancement`, `outcome-brief-to-reviewed-media`, `outcome-reference-continuity`, `outcome-reversible-tracked-edit`, `outcome-multitrack-finished-master`, `outcome-bounded-quality-improvement`.

**Affected test selectors:** `./gradlew :services:media:modules:production:rendering:test :services:media:modules:production:timeline:test` / `pnpm --filter @audio-video/ui exec vitest run src/screens/MediaProductRenderer.test.ts`. Run only those whose transitive inputs changed; preserve prior verified passes.

### Durable delivery, authorized actions and retention

**Owners:** `modules/production/delivery`, `adapters/agent-tools-media`, `modules/infrastructure/messaging`, `providers/aws-postgresql`, `runtime-contracts`, `libs/audio-video-client/src/operations.ts`, `libs/audio-video-client/src/canonical-operations.ts`.

**Immediately usable output:** A source-free client or agent can perform an authorized Media operation exactly once and reconcile an ambiguous result; a destination upload reports its actual authenticated acknowledgment; retention/revocation prevents disclosure.

**Integrated development exit:** J22/J25/J26 complete with durable destination CAS, project/artifact rights and currentness, exact authenticated tool mappings, destination readback and copy inventory/erasure constraints.

**Open task IDs (original register only):** `authorized-agent-delegation`, `delivery-export-destination-ack`, `outcome-acknowledged-delivery`, `outcome-authorized-agent-outcome`, `outcome-retention-and-erasure`.

**Affected test selectors:** `./gradlew :services:media:modules:production:delivery:test` / `./gradlew :services:media:adapters:agent-tools-media:test`. Run only those whose transitive inputs changed; preserve prior verified passes.

### Nonblocking historical cleanup and naming

**Owners:** `docs/implementation`, `docs/development/historical-content-preservation.json`, `scripts/media-historical-artifact-inventory.mjs`, `docs/README.md`, `AGENTS.md`.

**Immediately usable output:** A clean active documentation navigation and unchanged canonical source behavior; historical records classified and pinned without deleting retention-required assets.

**Integrated development exit:** The 42 protected artifacts are copied into an authenticated immutable off-main store, independently restored/hash-checked and references migrated before exact deletion. No functional Media surface waits for that deletion.

**Open task IDs (original register only):** `historical-artifact-retirement`.

**Affected test selectors:** `pnpm check:surface-docs`. Run only those whose transitive inputs changed; preserve prior verified passes.

## The 28 physical owners — exact implementation target

**`media.physical.adapters-agent-tools-media`** (`adapters/agent-tools-media`): Four authenticated Tools actions -> canonical Media jobs, durable invocation CAS and current-rights replay. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/adapters-agent-tools-media/README.md`. **OPEN:** public-events, authorized-agent-delegation.

**`media.physical.adapters-data-cloud-media`** (`adapters/data-cloud-media`): Optional downstream metadata-only integration; no Media job writer or OCR engine. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/adapters-data-cloud-media/README.md`. **OPEN:** none directly mapped; preserve working code, no rerun if unchanged.

**`media.physical.adapters-ledger`** (`adapters/ledger`): Optional RunLedger projection, one-writer CAS, stale/unknown/lost ACK readback. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/adapters-ledger/README.md`. **OPEN:** none directly mapped; preserve working code, no rerun if unchanged.

**`media.physical.apps-media-experience-explorer`** (`apps/media-experience-explorer`): Curated 47-screen/PDP3 journeys with narration, CSP/a11y, and explicit simulation labels. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/apps-media-experience-explorer/README.md`. **OPEN:** cross-surface-integration-harness.

**`media.physical.audio-video-observability`** (`audio-video-observability`): Real provider readiness, timestamp freshness, Prometheus metrics and 1/16/64 bounded host checks. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/audio-video-observability/README.md`. **OPEN:** service-observability, load-and-quality-profiles, quality-comparison-and-optimization.

**`media.physical.integration-tests`** (`integration-tests`): Actual source-free process+PostgreSQL/object-store+scanner/provider/media output and 30 journey/fault suites. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/integration-tests/README.md`. **OPEN:** load-and-quality-profiles, cross-surface-integration-harness, outcome-first-use-project, outcome-resumable-artifact-intake, outcome-transcript-to-reviewed-captions, outcome-authorized-voice-synthesis, outcome-vision-detection-and-tracking, outcome-grounded-cross-modal-result, outcome-audio-restoration, outcome-video-enhancement, outcome-brief-to-reviewed-media, outcome-reference-continuity, outcome-reversible-tracked-edit, outcome-two-dimensional-animation, outcome-three-dimensional-animation, outcome-scientific-simulation, outcome-validated-simulation-pass, outcome-translated-dubbed-video, outcome-music-effects-master, outcome-multitrack-finished-master, outcome-bounded-quality-improvement, outcome-durable-job-recovery, outcome-version-specific-review, outcome-acknowledged-delivery, outcome-offline-conflict-reconnect, outcome-structured-command-batch, outcome-authorized-agent-outcome, outcome-retention-and-erasure, outcome-provider-outage-safe-path, outcome-spatial-interactive-delivery, outcome-live-session-recovery, outcome-eligible-provider-catalog.

**`media.physical.launcher`** (`launcher`): Canonical authenticated runtime HTTP host: upload, scan, artifact, job, project, stream, cancel and recovery. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/launcher/README.md`. **OPEN:** transactional-event-outbox, rights-aware-cache, stream-session-authority, service-observability, http-operation-parity, authorized-agent-delegation, web-host, stt-streaming-and-caption, multimodal-child-orchestration, delivery-export-destination-ack, production-studio-host.

**`media.physical.libs-audio-video-client`** (`libs/audio-video-client`): Published ESM/CJS SDK, real CLI, capture adapters, narration/captions and actual decoded recording. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/libs-audio-video-client/README.md`. **OPEN:** structured-cli, web-host, vision-document-intelligence, grpc-source-capture, camera-source-capture, recorder-mux-and-final-artifact, offline-reconnect, interactive-demo-player.

**`media.physical.libs-audio-video-types`** (`libs/audio-video-types`): Strict TS schema/ABI and wire/project/clock parity with Java/OpenAPI/proto. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/libs-audio-video-types/README.md`. **OPEN:** none directly mapped; preserve working code, no rerun if unchanged.

**`media.physical.libs-audio-video-ui`** (`libs/audio-video-ui`): All applicable screens with actual host actions, typed denial/UNKNOWN, WCAG and responsive behavior. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/libs-audio-video-ui/README.md`. **OPEN:** web-host, voice-workflow-ui, project-timeline-engine, storyboard-and-shot-plan, tracked-region-reversible-edits, multitrack-composition-render, quality-comparison-and-optimization, versioned-review-and-approval, offline-reconnect, spatial-and-interactive-export, interactive-demo-player, production-studio-host, outcome-first-use-project, outcome-resumable-artifact-intake, outcome-transcript-to-reviewed-captions, outcome-authorized-voice-synthesis, outcome-vision-detection-and-tracking, outcome-grounded-cross-modal-result, outcome-audio-restoration, outcome-video-enhancement, outcome-brief-to-reviewed-media, outcome-reference-continuity, outcome-reversible-tracked-edit, outcome-two-dimensional-animation, outcome-three-dimensional-animation, outcome-scientific-simulation, outcome-validated-simulation-pass, outcome-translated-dubbed-video, outcome-music-effects-master, outcome-multitrack-finished-master, outcome-bounded-quality-improvement, outcome-durable-job-recovery, outcome-version-specific-review, outcome-acknowledged-delivery, outcome-offline-conflict-reconnect, outcome-structured-command-batch, outcome-authorized-agent-outcome, outcome-retention-and-erasure, outcome-provider-outage-safe-path, outcome-spatial-interactive-delivery, outcome-live-session-recovery, outcome-eligible-provider-catalog.

**`media.physical.libs-common`** (`libs/common`): Bounded shared transport, TLS/authorization/deadline and stable consumer ABI. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/libs-common/README.md`. **OPEN:** grpc-operation-parity, shared-engine-consolidation.

**`media.physical.libs-java-common`** (`libs/java/common`): Reusable model/codec/native host primitives, no duplicate processing pipeline. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/libs-java-common/README.md`. **OPEN:** shared-engine-consolidation, stt-model-and-quality, tts-model-and-rights, vision-model-and-geometry.

**`media.physical.libs-media-experience-simulation`** (`libs/media-experience-simulation`): Reproducible authored fixtures, explicit simulated status; never count as real provider effect. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/libs-media-experience-simulation/README.md`. **OPEN:** structured-cli, interactive-demo-player.

**`media.physical.modules-audio-streaming`** (`modules/audio-streaming`): Authenticated frames, clock/cursor/lease/ACK/backpressure/revoke/restart. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-audio-streaming/README.md`. **OPEN:** stream-session-authority, tts-streaming-and-finality, grpc-source-capture.

**`media.physical.modules-infrastructure-cache`** (`modules/infrastructure/cache`): SourceVersion+tenant+policyEpoch cache, immediate revocation/erasure safe invalidation. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-infrastructure-cache/README.md`. **OPEN:** rights-aware-cache.

**`media.physical.modules-infrastructure-messaging`** (`modules/infrastructure/messaging`): Transactional event outbox, append/consumer/destination ACK separate from job finality. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-infrastructure-messaging/README.md`. **OPEN:** transactional-event-outbox, public-events.

**`media.physical.modules-infrastructure-persistence`** (`modules/infrastructure/persistence`): One database authority, immutable revisions, atomic CAS and migration/restart. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-infrastructure-persistence/README.md`. **OPEN:** none directly mapped; preserve working code, no rerun if unchanged.

**`media.physical.modules-infrastructure-security`** (`modules/infrastructure/security`): Trusted current principal/rights/consent/retention and zero effect on unknown. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-infrastructure-security/README.md`. **OPEN:** none directly mapped; preserve working code, no rerun if unchanged.

**`media.physical.modules-integration-tests`** (`modules/integration-tests`): Cross-module contract and source-free positive/negative/restart consumer coverage. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-integration-tests/README.md`. **OPEN:** cross-surface-integration-harness, outcome-first-use-project, outcome-resumable-artifact-intake, outcome-transcript-to-reviewed-captions, outcome-authorized-voice-synthesis, outcome-vision-detection-and-tracking, outcome-grounded-cross-modal-result, outcome-audio-restoration, outcome-video-enhancement, outcome-brief-to-reviewed-media, outcome-reference-continuity, outcome-reversible-tracked-edit, outcome-two-dimensional-animation, outcome-three-dimensional-animation, outcome-scientific-simulation, outcome-validated-simulation-pass, outcome-translated-dubbed-video, outcome-music-effects-master, outcome-multitrack-finished-master, outcome-bounded-quality-improvement, outcome-durable-job-recovery, outcome-version-specific-review, outcome-acknowledged-delivery, outcome-offline-conflict-reconnect, outcome-structured-command-batch, outcome-authorized-agent-outcome, outcome-retention-and-erasure, outcome-provider-outage-safe-path, outcome-spatial-interactive-delivery, outcome-live-session-recovery, outcome-eligible-provider-catalog.

**`media.physical.modules-intelligence-ai-voice-libs-ai-voice-ui-react`** (`modules/intelligence/ai-voice/libs/ai-voice-ui-react`): Lawful accessible voice/phrase UI connected to approved TTS outputs. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-intelligence-ai-voice-libs-ai-voice-ui-react/README.md`. **OPEN:** voice-workflow-ui.

**`media.physical.modules-intelligence-multimodal-service`** (`modules/intelligence/multimodal-service`): Grounded source+time+rights child joins with durable parent and uncertainty. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-intelligence-multimodal-service/README.md`. **OPEN:** grpc-operation-parity, multimodal-child-orchestration, multimodal-grounding-and-quality.

**`media.physical.modules-intelligence-speech-libs-speech-audio-rust`** (`modules/intelligence/speech/libs/speech-audio-rust`): Native DSP/codec bounds, alias/cancellation/memory/JNI lifecycle. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-intelligence-speech-libs-speech-audio-rust/README.md`. **OPEN:** audio-repair-and-comparison, foley-stems-mix-master.

**`media.physical.modules-speech-stt-service`** (`modules/speech/stt-service`): Real lawful Whisper output, immutable word-clock transcript/caption and WER/CER. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-speech-stt-service/README.md`. **OPEN:** grpc-operation-parity, stt-model-and-quality, stt-streaming-and-caption, dubbing-and-translation.

**`media.physical.modules-speech-tts-service`** (`modules/speech/tts-service`): Real lawful Piper voice PCM/stream/audio artifact with rights/finality. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-speech-tts-service/README.md`. **OPEN:** grpc-operation-parity, tts-model-and-rights, tts-streaming-and-finality, dubbing-and-translation.

**`media.physical.modules-video-streaming`** (`modules/video-streaming`): Immutable video frame/sourceVersion/PTS/ROI/epoch stream readback. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-video-streaming/README.md`. **OPEN:** stream-session-authority, grpc-source-capture, camera-source-capture.

**`media.physical.modules-vision-vision-service`** (`modules/vision/vision-service`): Real OCI Vision detector/tracker and DI-only scene OCR with authenticated frame source. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/modules-vision-vision-service/README.md`. **OPEN:** grpc-operation-parity, vision-model-and-geometry, vision-document-intelligence, video-restoration-and-comparison, tracked-region-reversible-edits.

**`media.physical.providers-aws-postgresql`** (`providers/aws-postgresql`): Durable artifacts/job/captions/project/review/delivery schemas and clean migration. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/providers-aws-postgresql/README.md`. **OPEN:** transactional-event-outbox, stt-streaming-and-caption, tts-streaming-and-finality, delivery-export-destination-ack.

**`media.physical.runtime-contracts`** (`runtime-contracts`): Single Java domain/rights/version/clock/job/scan/project operation contracts. **Exit:** verified consumer API, exact actor/sourceVersion/rights/result and real positive+adverse/cancel/restart; affected focused suites; update `docs/surfaces/runtime-contracts/README.md`. **OPEN:** public-events, authorized-agent-delegation, project-timeline-engine, storyboard-and-shot-plan, versioned-review-and-approval.

## The 21 logical surface channels — no private implementations

**`media.surface.web`**: Real browser product project, artifact, job, edit/review/render and delivery operations. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** web-host, production-studio-host.

**`media.surface.embedded`**: Sandboxed origin-bound hosted playback, captions, branch/seek/replay and no privilege leak. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** interactive-demo-player.

**`media.surface.public-http`**: OpenAPI/route/implementation exact parity including authenticated errors. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** http-operation-parity.

**`media.surface.service-grpc`**: Current descriptor RPC inventory, method authorization, deadlines and streaming finality. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** grpc-operation-parity.

**`media.surface.grpc.stt`**: Real STT, streaming, language/model source/version and safe cancellation. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** stt-streaming-and-caption, grpc-operation-parity.

**`media.surface.grpc.tts`**: Real TTS, voice scope, decoded audio and stream lifecycle. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** tts-streaming-and-finality, grpc-operation-parity.

**`media.surface.grpc.vision`**: Real source-bound detection, video frame tracking and DI ROI. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** vision-model-and-geometry, grpc-operation-parity.

**`media.surface.grpc.multimodal`**: Grounded child/parent orchestration and provenance. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** multimodal-child-orchestration, grpc-operation-parity.

**`media.surface.sdk`**: Packaged ESM/CJS exact canonical routes, unsupported legacy calls fail closed. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** already covered by unchanged child code.

**`media.surface.cli`**: Real artifact/job/capture/record commands, JSON errors and exit codes. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** structured-cli.

**`media.surface.agent-tools`**: Four delegated rights-bound, once-fenced tool actions. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** authorized-agent-delegation.

**`media.surface.events`**: Versioned lifecycle event identity and source state/currentness. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** public-events.

**`media.surface.integrations`**: Shared public identity, DI-only OCR, optional Data Cloud. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** vision-document-intelligence.

**`media.surface.types-library`**: Typed TS source parity and invalid/overflow test paths. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** already covered by unchanged child code.

**`media.surface.ui-library`**: Accessible reusable screen/Studio widgets and action ports. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** web-host, voice-workflow-ui.

**`media.surface.explorer`**: Authored deterministic scenario and labeled preview, not backend execution. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** already covered by unchanged child code.

**`media.surface.desktop-archive`**: No active production imports; compatibility-only archived source. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** already covered by unchanged child code.

**`media.surface.recorder-orchestrator`**: Unattended real recapture+approved narration+captions+playable output. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** recorder-mux-and-final-artifact.

**`media.surface.capture-adapters`**: Real browser/desktop/mobile/terminal/file/API/gRPC/camera capture with permissions. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** grpc-source-capture, camera-source-capture.

**`media.surface.production-studio`**: Actual revision editor, timeline, color, mix, render, review, export and accessibility. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** production-studio-host.

**`media.surface.interactive-demo-player`**: Safe branching replay with exact source time, caption and origin policy. Bind to registered physical owner and actual HTTP/gRPC/SDK/CLI/UI/Tools event protocol, permissions and truthful failure; cross-interface integration test; no new writer. **OPEN:** interactive-demo-player.

## The seven composed product contracts

**`media.composition.repository-root`**: All advertised user/API/agent experiences and 469 leaf requirements are source-grounded and runnable. Run the actual installed/hosted positive outcome with shared version/actor/PTS/finality across children plus deny/restart/UNKNOWN, not a suite of mock-only child successes.

**`media.composition.ingestion-and-versioned-artifacts`**: Source-bound upload -> scanner -> immutable version -> authorized read/range and restart. Run the actual installed/hosted positive outcome with shared version/actor/PTS/finality across children plus deny/restart/UNKNOWN, not a suite of mock-only child successes.

**`media.composition.governed-job-execution`**: Authenticated request -> durable attempt -> provider receipt -> UNKNOWN/reconcile -> finality and outbox. Run the actual installed/hosted positive outcome with shared version/actor/PTS/finality across children plus deny/restart/UNKNOWN, not a suite of mock-only child successes.

**`media.composition.speech-and-caption-workflows`**: Lawful audio -> STT transcript -> corrected caption version, real TTS output. Run the actual installed/hosted positive outcome with shared version/actor/PTS/finality across children plus deny/restart/UNKNOWN, not a suite of mock-only child successes.

**`media.composition.vision-and-multimodal-analysis`**: Verified frame/ROI/PTS -> detector/DI OCR -> source-grounded child fusion. Run the actual installed/hosted positive outcome with shared version/actor/PTS/finality across children plus deny/restart/UNKNOWN, not a suite of mock-only child successes.

**`media.composition.creation-composition-and-delivery`**: Project timeline -> render/mix/animation/simulation -> review -> delivered checksum receipt. Run the actual installed/hosted positive outcome with shared version/actor/PTS/finality across children plus deny/restart/UNKNOWN, not a suite of mock-only child successes.

**`media.composition.client-and-machine-interfaces`**: Same semantic meaning across HTTP/gRPC/SDK/CLI/UI/Tools/events, no bypass or invented route. Run the actual installed/hosted positive outcome with shared version/actor/PTS/finality across children plus deny/restart/UNKNOWN, not a suite of mock-only child successes.

## Implementation submodules outside the original registered surface roster

They remain legitimate Media engineering source under existing compositions; do not invent lifecycle surface IDs just to implement/test them.

- `modules/production/animation`: Actual decoded 2D PNG/GIF with exact frame clock, bounded assets and persistent artifact later.

- `modules/production/timeline`: Canonical ProjectRevision head + Timeline/Scene/Track/Clip mapping, one durable CAS writer.

- `modules/production/simulation`: Bounded SI unit solver, deterministic output; do not call simulated data measurement.

- `modules/production/spatial`: Valid GLB with versioned coordinate conversion and disclosed float32 losses.

- `modules/production/audio-mixing`: Decoded WAV/stem mixer, actual peaks and sourced A/B comparison.

- `modules/production/rendering`: Real decodable video+audio+caption mux, exact PTS/digest and durable output.

- `modules/production/review`: Issued reviewer case/version CAS; ACCEPT statement is not human approval.

- `modules/production/delivery`: Authenticated actual destination checksum/ACK, durable lost ACK reconciliation.

- `modules/production/dubbing`: Rights-scoped translation, lawful voice, alignment and playable final audio.

- `modules/vision/vision-service/src/main/java/com/ghatana/audio/video/vision/scenetext`: Trusted Media frame/ROI/PTS reader and public DI-only OCR.

- `providers/aws-postgresql`: Scanner+artifact release decision, version-bound verified attestation and no untrusted release.

## Thirty real business outcomes: single task identity, explicit acceptance

| Journey | Area | Behavior to run through a real client |
| --- | --- | --- |
| J-01 | workspace-project | Real sign-in/workspace/project revision; wrong tenant, duplicate create.; actual output, denial, UNKNOWN/restart |
| J-02 | headless-media | Real chunked upload/versioned artifact and corrupt/resume/restart.; actual output, denial, UNKNOWN/restart |
| J-03 | speech-voice | Real licensed audio -> transcript revision -> corrected caption; revoke/UNKNOWN/restart.; actual output, denial, UNKNOWN/restart |
| J-04 | speech-voice | Lawful voice -> real decoded audio; denied locale/profile/revoke.; actual output, denial, UNKNOWN/restart |
| J-05 | vision-multimodal | Actual image/video geometry+track source PTS; malformed ROI.; actual output, denial, UNKNOWN/restart |
| J-06 | vision-multimodal | Real STT/Vision+DI child -> grounded typed response; wrong clock/rights.; actual output, denial, UNKNOWN/restart |
| J-07 | creative-preview | Real denoise/declip measured A/B with source preservation.; actual output, denial, UNKNOWN/restart |
| J-08 | studio-video | Real codec/frame repair and independent measured comparison.; actual output, denial, UNKNOWN/restart |
| J-09 | studio-video | Versioned brief/storyboard -> render -> review output.; actual output, denial, UNKNOWN/restart |
| J-10 | studio-video | Rights-checked conditioned output, continuity metrics and typed unavailability.; actual output, denial, UNKNOWN/restart |
| J-11 | studio-video | Real tracked ROI mask edit with precise version CAS and undo.; actual output, denial, UNKNOWN/restart |
| J-12 | creative-preview | Deterministic 2D animation renders decodable frames and golden curves.; actual output, denial, UNKNOWN/restart |
| J-13 | creative-preview | Rig/3D spatial render with coordinate/kinematic correctness.; actual output, denial, UNKNOWN/restart |
| J-14 | creative-preview | Unit-correct dynamics and instrument values; solver negatives.; actual output, denial, UNKNOWN/restart |
| J-15 | creative-preview | Executable constrained pass with semantic validity and abstention.; actual output, denial, UNKNOWN/restart |
| J-16 | speech-voice | Actual translation+legal dubbing, lip/timing metadata and source rights.; actual output, denial, UNKNOWN/restart |
| J-17 | creative-preview | Playable stems/foley/mix master with lawful input and peak caps.; actual output, denial, UNKNOWN/restart |
| J-18 | studio-video | Combined video+audio+caption+graphic color render with checksum.; actual output, denial, UNKNOWN/restart |
| J-19 | studio-video | Real quality metric and bounded optimization/reversible comparison.; actual output, denial, UNKNOWN/restart |
| J-20 | headless-media | Job pending/running/UNKNOWN/terminal across real process restart.; actual output, denial, UNKNOWN/restart |
| J-21 | workspace-project | Immutable-review approval invalidated by changed source revision.; actual output, denial, UNKNOWN/restart |
| J-22 | delivery-agents | Actual export/publish destination ACK, lost-ACK reconciliation.; actual output, denial, UNKNOWN/restart |
| J-23 | workspace-project | Encrypted offline edits, fresh-rights reconnect, version conflict handling.; actual output, denial, UNKNOWN/restart |
| J-24 | headless-media | Authenticated CLI JSON batch with true finality and typed failures.; actual output, denial, UNKNOWN/restart |
| J-25 | delivery-agents | Four agent handlers authorized delegate, no duplicate side effects.; actual output, denial, UNKNOWN/restart |
| J-26 | delivery-agents | Real revoke/hold/deletion and no post-erasure disclosure.; actual output, denial, UNKNOWN/restart |
| J-27 | headless-media | Unavailable/degraded/no-fallback/UNKNOWN behavior without fake success.; actual output, denial, UNKNOWN/restart |
| J-28 | creative-preview | Real 360/spatial/interactive export and viewer fidelity.; actual output, denial, UNKNOWN/restart |
| J-29 | recorder-live | Real media loss/reconnect/consent revoke and bounded stream recovery.; actual output, denial, UNKNOWN/restart |
| J-30 | vision-multimodal | Real qualified model/voice/host readiness with unavailable cases.; actual output, denial, UNKNOWN/restart |

## PDP/contract and later gtool-ready configuration — no gtool work

Keep `.product-experience/` as PDP0–3 meaning and stable surface IDs; preserve declarative `config/closure/consumer.json`, phase-program, phase-binding and obligation refs **as source paths only**. No gtool, phase status, seals or evidence actions. Run source-oriented `pnpm check:surface-roster`, `pnpm check:surface-docs`, `pnpm check:capability-implementation-crosswalk`, and affected OpenAPI/proto/SDK parity only when their inputs change. Reconcile stale registry counts against compiled current handler descriptors; never invent 45th/46th RPC to make counts match.

All **469 PDP0 leaf requirements / 38 families** remain in the original crosswalk; its 463 `NOT_IMPLEMENTED` and 6 `OPTIONAL_DEFERRED` are conservative whole-task classifications, not proof local engines are absent. For every leaf, identify exact input, public operation, actor/permission, real output, state, validation and negative case; update existing crosswalk only on direct tested behavior, not broad family inference.

Shared identity/workspace remains an owner-issued public boundary; a local signed DEV_ONLY issuer is not production membership. DI alone owns OCR, Media owns frame/ROI/PTS; Kernel OCR consumer is independent. Data Cloud is optional, not a processing dependency. Real provider rights/labeled gold and named production host remain true positive qualification inputs. The 42 retained history artifacts are not a functional blocker and may be removed only after verified immutable external archive readback.

## Definition of dev complete

Every active public API and advertised feature works at its genuine supported scope with actual client-visible data, source/rights/clock/tenant/finality, negative/revoke/timeout/UNKNOWN/restart checks, meaningful resource/quality tests, documented configured runtimes, coherent stable source registries and all 30 real journeys. Nothing is marked complete by planning or by optional gtool configuration alone.
