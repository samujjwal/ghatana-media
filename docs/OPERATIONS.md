# Media operations

> This guide describes operational behavior and does not report current PDP status or product meaning. Consult the [PDP source index](../.product-experience/README.md) for phase-owned definitions and live source-pinned status. No Media application has been released.

## Operational posture

Media has an active local runtime and an internal-preview service contract.
The local profile is a diagnostic composition; production-like profiles are
gated on durable artifact/job/stream state, consent/privacy maintenance,
eligible providers, and configured integrations. A local run must not be
reported as production durability, media quality, privacy-erasure, or
availability certification.

Persistent hosts always require atomic native lifecycle intents for core
execution. Full-product readiness additionally requires the native feed store,
healthy policy engine, and workspace authorization dependency. An isolated
development run may opt into core execution with
`MEDIA_ISOLATED_DEVELOPMENT_EXECUTION=true` while those protected feed
dependencies are unavailable; the health response continues to report
`fullProductReady=false`. Use this flag only with isolated development stores.

The executable entrypoint is
com.ghatana.media.launcher.MediaLauncher in launcher.
Configuration is parsed by MediaRuntimeConfig and provider/store
implementations in the launcher and durable provider modules.

## Profiles and configuration

Supported profiles are local, dev, development, test, ci, staging, production,
prod, sovereign, integration, and e2e, selected by MEDIA_RUNTIME_ENVIRONMENT or
MEDIA_PROFILE. The default is local. One canonical classifier marks staging,
production, prod, sovereign, integration, and e2e as production-like
(deployed); every component — launcher composition, security filter, durable
provider state, provider clients, and gRPC transport policy — shares it.

| Area | Configuration | Default or rule |
| --- | --- | --- |
| Enablement | MEDIA_RUNTIME_ENABLED | false; must be true to bind HTTP |
| Isolated development readiness | MEDIA_ISOLATED_DEVELOPMENT_EXECUTION | false; true is accepted only with `MEDIA_RUNTIME_ENVIRONMENT=dev`; requires atomic lifecycle writers and reports full product readiness separately |
| HTTP/body | MEDIA_HTTP_PORT, MEDIA_MAX_BODY_BYTES, MEDIA_MAX_CHUNK_BYTES | Port 8093; body 8 MiB max 32 MiB; chunk 4 MiB and no larger than body |
| Transcription cache | `modules/infrastructure/cache` | Serialized cache entry limit 1 MiB UTF-8; service bounds outgoing serialization and rejects oversized incoming values before decode, but the cache adapter may materialize an inbound string before this check |
| Artifact/job bounds | MEDIA_MAX_ARTIFACT_BYTES, MEDIA_JOB_TIMEOUT_MS, MEDIA_MAX_CONCURRENT_JOBS | Artifact 2 GiB maximum (deployment may configure lower); job timeout 900000 ms max 24h; concurrency 64 max 10000 |
| Store selection | MEDIA_ARTIFACT_STORE_ID, MEDIA_JOB_STORE_ID, MEDIA_STREAM_STORE_ID | Required durable store IDs in production-like profiles (staging/production/prod/sovereign/integration/e2e) |
| Local stores | MEDIA_LOCAL_STORES_ENABLED, MEDIA_LOCAL_PROVIDER_ENABLED, MEDIA_LOCAL_STORAGE_ROOT | Disabled by default; root build/media-runtime-local; local stores/providers are non-durable/non-production-eligible |
| External provider | MEDIA_HTTP_PROVIDER_ENDPOINT, MEDIA_HTTP_PROVIDER_TIMEOUT_MS, MEDIA_HTTP_PROVIDER_PRIORITY, MEDIA_HTTP_PROVIDER_MAX_RESPONSE_BYTES, MEDIA_HTTP_PROVIDER_REGION, MEDIA_HTTP_PROVIDER_DATA_RETENTION, MEDIA_HTTP_PROVIDER_TOKEN_REFERENCE, MEDIA_HTTP_PROVIDER_JOB_TYPES | Endpoint blank means unconfigured; production requires HTTPS, token reference, region, and known retention; remote fallback is not safe for ambiguous timeouts |
| Durable PostgreSQL | MEDIA_POSTGRES_JDBC_URL, MEDIA_POSTGRES_USER, MEDIA_POSTGRES_PASSWORD_REFERENCE, MEDIA_POSTGRES_DRIVER, MEDIA_POSTGRES_POOL_SIZE, MEDIA_POSTGRES_CONNECTION_TIMEOUT_MS | Typed password reference; pool default 16, connection timeout 10000 ms |
| Durable object store | MEDIA_S3_BUCKET, MEDIA_S3_PREFIX, MEDIA_S3_REGION, MEDIA_S3_ENDPOINT, MEDIA_S3_PATH_STYLE, MEDIA_S3_REQUEST_CHECKSUM_CALCULATION, MEDIA_S3_ACCESS_KEY_REFERENCE, MEDIA_S3_SECRET_KEY_REFERENCE | Prefix default media-runtime, region default us-east-1; use encrypted object storage and typed references |
| Consent/admin | MEDIA_CONSENT_ADMINISTRATION_ID, MEDIA_PRIVACY_MAINTENANCE_ID, MEDIA_PRIVACY_MAINTENANCE_INTERVAL_SECONDS, MEDIA_PRIVACY_PURGE_BATCH_SIZE | Consent authority and privacy maintenance must be selected for durable operation; maintenance interval default is one day |
| Retention | MEDIA_JOB_RETENTION_DAYS, MEDIA_STREAM_RETENTION_DAYS | Configure according to approved retention policy; maintenance must remove physical data, not only metadata |
| Native lifecycle feed | PostgreSQL native store and policy providers | Persistent hosts require atomic native lifecycle writes for core execution; full-product readiness also requires the feed store, policy engine, and workspace authorization. Protected operations remain unavailable without request-scoped workspace authority. |
| Native lifecycle subscriber | MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED, _WORKSPACE_ID, _TOKEN_FILE or _TOKEN_URL / _CLIENT_ID / _CLIENT_SECRET_FILE, _PAGE_SIZE, _POLL_INTERVAL_MS | Disabled by default. Opt-in requires an exact workspace, exactly one supported token source, configured Media/Shared OIDC trust, a ready policy runtime with owner snapshot and healthy durable audit sink, and current membership for the four subscriber operations. Client credentials are limited to `media-lifecycle-subscriber`. Page size defaults to 100 (1–100); fixed-delay poll interval defaults to 5000 ms (1000–300000). |
| Event Plane bridge | MEDIA_EVENT_PLANE_ENABLED, _URL, _STREAM_ID, _TOKEN_REFERENCE, _READ_TOKEN_REFERENCE, _TIMEOUT_MS | Optional outbound DEV_ONLY bridge; defaults off and never gates core readiness. If enabled, set separate append/read secret references and an explicit enable flag when legacy bridge settings are present. Missing configuration is NOT_CONFIGURED; observed transport failure is DEGRADED. If explicitly enabled in a production-like profile, the bridge is NOT_ADMITTED and not production-eligible. |
| Redaction | MEDIA_SEMANTIC_REDACTION_PROVIDER_ID | Required when a request demands semantic de-identification |
| Auth | MEDIA_API_KEY, bootstrap API-key settings, MEDIA_JWT_HMAC_SECRET_REFERENCE, MEDIA_JWT_ISSUER, MEDIA_JWT_AUDIENCE | Business routes require tenant/principal identity and permission; use typed secret references |
| DEV_ONLY project timeline | MEDIA_OIDC_REQUIRED, MEDIA_DEV_IDENTITY_ENABLED, MEDIA_PROJECT_TIMELINE_DEV_ENABLED, MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL, MEDIA_PROJECT_TIMELINE_SCHEMA, MEDIA_PROJECT_TIMELINE_POSTGRES_USER, MEDIA_PROJECT_TIMELINE_POSTGRES_PASSWORD_REFERENCE | Enable timeline and exactly one authentication mode, profile exactly `dev`, loopback PostgreSQL only, isolated `media_dev_*` schema; applies only the local project migration |

Production-like profiles (staging, production, prod, sovereign, integration,
and e2e) forbid local stores/providers and require selected durable stores,
consent authority where external providers are used, and production-eligible
providers. Never put secret values in a configuration file, command line, log,
or incident ticket.

The native lifecycle subscriber starts only when
`MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED=true`. Set the exact
`MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID` and configure exactly one token
source. For a protected rotated bearer file, set
`MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_TOKEN_FILE`; the worker rereads the file at
each authorization boundary. For client credentials, set
`MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_TOKEN_URL`, fixed
`MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_ID=media-lifecycle-subscriber`, and
`MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CLIENT_SECRET_FILE` pointing to a protected
secret file. The source obtains and refreshes short-lived OIDC tokens; do not put
the secret value in environment variables. The two token sources are mutually
exclusive. Configure Media's OIDC verifier and Shared Auth Gateway for the same
trusted RS256 issuer, JWKS, and audience. Set Media's
`MEDIA_OIDC_ISSUER`, `MEDIA_OIDC_JWKS_URI`, and `MEDIA_OIDC_AUDIENCE` to those
values and set `MEDIA_OIDC_TENANT_CLAIM=tenantId`; Shared requires that exact
claim. Set
`WORKSPACE_AUTH_POLICY=OIDC_RS256` in Shared and configure
`WORKSPACE_OIDC_ISSUER`, `WORKSPACE_OIDC_JWKS_URL`,
`WORKSPACE_OIDC_AUDIENCE`, and `WORKSPACE_OIDC_PURPOSE`; its default HS256
policy will reject this bearer.
The Media policy runtime must load the owner-authored snapshot using
`MEDIA_POLICY_SNAPSHOT_PATH` and its pinned
`MEDIA_POLICY_SNAPSHOT_SHA256`, and its durable policy-audit sink must be
healthy. The subscriber does not start when these policy inputs, audit
readiness, Shared auth, or workspace authorization are unavailable.
The access token must carry the matching `sub`, `tenantId`, configured `purpose`,
`typ=Bearer`, `iat`, `nbf`, `exp`, and `jti` claims. Provision current membership
for exactly these scopes:

- `media.operation.lifecycle-events.read.v1`
- `media.operation.lifecycle-events.checkpoint.read.v1`
- `media.operation.lifecycle-events.projection.apply.v1`
- `media.operation.lifecycle-events.checkpoint.ack.v1`

Bind the owner-authored policy rules to the exact subscriber principal and
workspace. Projection policy targets the exact `media.lifecycle.v1` subscription;
the event's `eventRef` remains present in the decision attributes for audit.
Do not use wildcard targets.

The worker does not use terminal-job readback. It resolves Shared membership
before checkpoint read, feed-page read, each individual projection effect, and
checkpoint ACK. A non-empty page of `n` events therefore makes `n + 3`
sequential membership lookups; an empty page makes two. Polls do not overlap,
and fixed delay prevents an unbounded backlog. Membership does not establish
producer rights or production eligibility. Keep the
subscriber disabled until the issuer trust and owner-provisioned membership
have been configured in the target environment. Provision the membership for
Media's issuer-qualified OIDC subject
(`oidc:<first 12 bytes of SHA-256(issuer), lowercase hex>:<subject>`), not an
email or display name.

## Startup and shutdown

For a local HTTP lifecycle check:

    MEDIA_RUNTIME_ENABLED=true \
    MEDIA_RUNTIME_ENVIRONMENT=local \
    MEDIA_LOCAL_STORES_ENABLED=true \
    MEDIA_LOCAL_PROVIDER_ENABLED=true \
    MEDIA_LOCAL_STORAGE_ROOT="$PWD/build/media-runtime-local" \
    MEDIA_HTTP_PORT=8093 \
    ./gradlew :services:media:launcher:run

The launcher composes stores, consent authorities, processing/streaming
providers, semantic redaction, privacy maintenance, and lifecycle publication
before binding HTTP. It requires at least one ready processing and one ready
streaming provider. Stop with SIGTERM/Ctrl-C; the shutdown hook closes consent
administration, privacy maintenance, and runtime resources. Wait for clean exit
before restart.

The local file artifact store may leave files under the configured root, but
local job and stream indexes are in memory. A local restart therefore loses
active job/stream state and leases; it is not restart-durable.

### DEV_ONLY project and timeline preview

The optional project lane is independent of the canonical route manifest. To
enable it, set `MEDIA_RUNTIME_ENABLED=true`, `MEDIA_RUNTIME_ENVIRONMENT=dev`,
and `MEDIA_PROJECT_TIMELINE_DEV_ENABLED=true`. On the persistent owner target
use `MEDIA_OIDC_REQUIRED=true`, `MEDIA_DEV_IDENTITY_ENABLED=false` and
`MEDIA_RIGHTS_DEV_ENABLED=true`. Sign in with [PKCE](../deploy/local-dev/README.md#local-owner-sign-in-with-pkce).
Supply `MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL` with a loopback PostgreSQL
URL, a `MEDIA_PROJECT_TIMELINE_SCHEMA` beginning with `media_dev_`, a database
user, and a `MEDIA_PROJECT_TIMELINE_POSTGRES_PASSWORD_REFERENCE` such as
`secret:env:MEDIA_DEV_PROJECT_DB_PASSWORD`. The lane creates and migrates only
that named schema. It does not run the project migration from production-like
runtime composition.

Only for a separate disposable preview with `MEDIA_DEV_IDENTITY_ENABLED=true`
and `MEDIA_OIDC_REQUIRED=false`, mint a short-lived local token:

    node scripts/media-dev-identity-token.mjs --tenant local-tenant --subject local-owner \
      --permission media:project:dev:read --permission media:project:dev:create \
      --permission media:project:dev:write

The `/dev/v1/context` endpoint returns a synthetic owner-scoped development
workspace. `POST /dev/v1/projects` accepts its exact
`selectedAuthorizedWorkspaceId`, a title, and a stable request ID. The host
returns a committed empty project revision; `POST /dev/v1/projects/{id}/timelines`
adds an empty timeline snapshot by expected-head compare-and-set. Project and
exact revision reads are available under `/dev/v1/projects/{id}` and
`/dev/v1/projects/{id}/revisions/{revisionId}`. These routes require a verified
DEV_ONLY token even when a local bearer token has other Media permissions.
The synthetic workspace grants no Shared membership or production authority.

### DEV_ONLY browser artifact intake

The Explorer's separate `/dev-artifact-intake.html` page is a local browser
consumer of the existing canonical artifact routes. Run the Media-owned Vite
host on loopback and configure its proxy to the same local Media launcher. The
page keeps the bearer token in memory, reads the verified DEV_ONLY host context,
and forwards only `/api/v1/artifacts` requests through the configured loopback
proxy. It does not add an HTTP route or accept a remote API origin.

Before enabling upload, the page reads `GET /dev/v1/artifact-upload-policy`.
That DEV_ONLY route requires a signed token with `media:artifact:create` and
returns exactly `{schemaVersion:"media.dev.artifact-upload-policy.v1",
scope:"DEV_ONLY",maxChunkBytes:<runtime.config().maximumChunkBytes>}`. It is
available with project/timeline storage disabled and is not part of OpenAPI or
production route admission. The client limits each sequential chunk to the
smaller of this host bound and its 5 MiB resource cap.

Mint a short-lived token with context-read and artifact permissions:

    node scripts/media-dev-identity-token.mjs --tenant local-tenant --subject local-owner \
      --permission media:project:dev:read \
      --permission media:artifact:create --permission media:artifact:write

The signed host context reports whether artifact upload and read scopes are
actually present. The browser does not decode JWT claims or assert them itself.
The launcher still authorizes each canonical request using the verified token.
Select an accurate classification and retention value before upload; those
request metadata values do not establish source ownership, rights, consent,
processing authority, or Shared membership. Completion confirms a stored
artifact receipt only. Inspecting metadata does not prove that bytes are
available for processing or delivery.

The Explorer upload route uses the existing bounded chunked SDK path and reads
metadata for the exact artifact ID returned by completion. A lost mutation
response remains UNKNOWN and must be reconciled by the existing session or
same-key contract before another identity is used. Local Postgres/S3 restart
evidence is development evidence only; it does not establish production
storage admission or J-02 acceptance.

### DEV_ONLY timeline clip references

To attach a local clip, first use the existing artifact-intake page to upload
the media (or locate an existing owner artifact), then copy the exact artifact
ID. Connect to `/dev-project-timeline.html` using a short-lived DEV_ONLY token
with project read/create/write permissions and `media:artifact:read` for the
clip inspection/attachment. The timeline page reads the exact owner artifact
through the existing `GET /api/v1/artifacts/{id}` route and verifies that its
tenant and principal match the signed local context. Select the returned exact
artifact version, then attach or remove its clip reference with the isolated
project-head compare-and-set edit. Source in/out and story start/duration are
decimal-string rational values; successful edits append immutable project
revisions. After a launcher restart, reopen the exact revision ID and inspect
its clip reference to verify persisted state.

`media:artifact:read` is needed for clip source inspection/attachment; it is
not needed by the upload/intake example above. These clip references remain
`DEV_ONLY` and establish no current rights or revocation checks, decoder-clock
verification, overlap semantics, rendering, Shared membership, or production
authority. The canonical production routes and CLI admission remain unchanged.

### Private development authorization provisioning

Use one isolated development installation for Media, Shared membership, policy,
and private PostgreSQL/S3. The deployment operator must install the root-managed
exact target allowlist at `MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_FILE`, wire
the local issuer and durable providers, and supply the owner-authored policy
snapshot through `MEDIA_POLICY_SNAPSHOT_PATH` plus its pinned
`MEDIA_POLICY_SNAPSHOT_SHA256`. The target file uses
`media.dev.source-rights-target-allowlist.v1` and binds one exact PostgreSQL/S3
development target; the path is root-owned, non-group/world-writable, and
symlink-free. The policy file uses `media.policy-snapshot.v1`. Full-product
readiness also requires one healthy durable policy-audit sink and current Shared
workspace authorization. Use the private Shared membership procedure at
`ghatana-shared/shared-services/auth-gateway/OPERATIONS.md` and grant the
operator only the exact operation scopes needed.

For the supported generated nonhuman WAV case, build the separate
`media-dev-source-rights` entry point with `:services:media:launcher:installDist`.
The source owner runs `plan` first, then `apply` with the same exact report
version, operation, purpose, region, provider-retention, expiry, and correlation
ID. Set `MEDIA_RUNTIME_ENVIRONMENT=dev`, `MEDIA_OIDC_REQUIRED=true`, the source
owner's OIDC verifier configuration, and the root-managed exact target allowlist
path. Supply the short-lived OIDC access token from a protected file on stdin;
the verified principal must own the exact report and have
`media:source-rights:dev:provision`.

    launcher/build/install/launcher/bin/media-dev-source-rights plan \
      --report-artifact-id "$MEDIA_SOURCE_REPORT_ARTIFACT_ID" \
      --report-version-id "$MEDIA_SOURCE_REPORT_VERSION_ID" \
      --operation "$OWNER_APPROVED_OPERATION" \
      --purpose "$OWNER_APPROVED_PURPOSE" \
      --region "$OWNER_APPROVED_REGION" \
      --provider-retention "$OWNER_APPROVED_PROVIDER_RETENTION" \
      --expires-at "$OWNER_APPROVED_EXPIRY" \
      --correlation-id "$MEDIA_SOURCE_RIGHTS_CORRELATION_ID" \
      < "$MEDIA_SOURCE_RIGHTS_TOKEN_FILE"

Review `PLAN_VALID` (or `ALREADY_REGISTERED_EXACT` on an exact replay) and the
source/report references before repeating the command with `apply`. This
report-backed path remains limited to Media-generated `DEV_ONLY` master reports
that verify to a source-holder-owned nonhuman WAV; it writes an
`ORIGINAL_NONHUMAN` record with human consent explicitly not applicable.

For an owner-supplied artifact version, use the same entry point's `source` mode.
It binds the authenticated source owner to the exact tenant, artifact, opaque
version, content SHA-256, persisted workspace, and owner-supplied source-clock,
provenance, operation, purpose, region, retention and expiry values. It streams
the registered bytes and verifies the length and SHA-256 before `apply` can
write a source-rights record. Supported content types are read from the exact
artifact record; this mode handles WAV and non-WAV sources.

    launcher/build/install/launcher/bin/media-dev-source-rights plan \
      --source-artifact-id "$MEDIA_SOURCE_ARTIFACT_ID" \
      --source-version-id "$MEDIA_SOURCE_VERSION_ID" \
      --source-kind "$MEDIA_SOURCE_KIND" \
      --human-consent-disposition "$MEDIA_HUMAN_CONSENT_DISPOSITION" \
      --consent-decision-id "$MEDIA_CONSENT_DECISION_ID" \
      --source-clock-evidence-ref "$MEDIA_SOURCE_CLOCK_EVIDENCE_REF" \
      --provenance-ref "$MEDIA_SOURCE_PROVENANCE_REF" \
      --operation "$OWNER_APPROVED_OPERATION" \
      --purpose "$OWNER_APPROVED_PURPOSE" \
      --region "$OWNER_APPROVED_REGION" \
      --provider-retention "$OWNER_APPROVED_PROVIDER_RETENTION" \
      --expires-at "$OWNER_APPROVED_EXPIRY" \
      --correlation-id "$MEDIA_SOURCE_RIGHTS_CORRELATION_ID" \
      < "$MEDIA_SOURCE_RIGHTS_TOKEN_FILE"

### One-session J18 owner setup

Prepare the six-input pack with
[`j18-multitrack-v1`](../examples/media-reference-pack/j18-multitrack-v1/README.md)
or use the owner's actual assets. The pack is synthetic development input only;
the owner must replace the `ov-1` attribution placeholder with genuine
owner-authored content and provide truthful provenance. The source holder must
record only rights and consent facts that are true for each exact version. A
synthetic manifest is not rights or consent evidence.

Before upload or rights provisioning, the authorized host operator starts the
existing persistent target with its actual state directory. The installed
rights command depends on its running durable PostgreSQL/S3 providers and OIDC
issuer; do not recreate credentials or volumes:

```sh
python3 deploy/local-dev/stack.py status --state-dir "$MEDIA_STATE_DIR" --shared-root ../ghatana-shared
python3 deploy/local-dev/stack.py up --state-dir "$MEDIA_STATE_DIR" --shared-root ../ghatana-shared
```

With the existing target running, use the authenticated Media project/source
workflow to upload each exact source version, read back its artifact ID,
version, digest, owner, and workspace. Create the empty project and timeline;
read back the exact head revision and timeline semantic version before any
source attachment. Record and verify a genuine exact-version DEV_ONLY
`MEDIA_RIGHTS` / `PROCESSING` attestation for each of the six sources through
the authenticated rights-attestation workflow. This is distinct from the
canonical source record below.

After the installed `media-dev-source-rights` distribution is ready, provision
each exact input with the finite `j18-composition-v1` bundle. It binds only these
pairs: `media.operation-slice.attach-source-asset` with
`media.project.source-asset.attach`, and
`media.operation.action.submit-render` with `media.recording.render`. Do not
replace the render purpose with `media.project.render`. Use the same complete
arguments and protected OIDC token for `plan` and `apply`; review the planned
exact artifact/version/digest/workspace and pair readback before applying:

```sh
source_args=(
  --authorization-bundle j18-composition-v1
  --source-artifact-id "$MEDIA_SOURCE_ARTIFACT_ID"
  --source-version-id "$MEDIA_SOURCE_VERSION_ID"
  --source-kind "$MEDIA_SOURCE_KIND"
  --human-consent-disposition "$MEDIA_HUMAN_CONSENT_DISPOSITION"
  --consent-decision-id "$MEDIA_CONSENT_DECISION_ID"
  --source-clock-evidence-ref "$MEDIA_SOURCE_CLOCK_EVIDENCE_REF"
  --provenance-ref "$MEDIA_SOURCE_PROVENANCE_REF"
  --region "$OWNER_APPROVED_REGION"
  --provider-retention "$OWNER_APPROVED_PROVIDER_RETENTION"
  --expires-at "$OWNER_APPROVED_EXPIRY"
  --correlation-id "$MEDIA_SOURCE_RIGHTS_CORRELATION_ID"
)
launcher/build/install/launcher/bin/media-dev-source-rights plan "${source_args[@]}" \
  < "$MEDIA_SOURCE_RIGHTS_TOKEN_FILE"
# Inspect PLAN_VALID and the exact pair/readback output, then apply the same request.
launcher/build/install/launcher/bin/media-dev-source-rights apply "${source_args[@]}" \
  < "$MEDIA_SOURCE_RIGHTS_TOKEN_FILE"
```

Repeat for each source version with an owner-selected correlation ID. Do not
silently expand, replace, or backfill an immutable registration; if a version
already has a different bundle, use a legitimate replacement version or a
supported rights-revision workflow. Prepare the
existing `media.policy-snapshot.v1` from actual project and source readbacks;
bind the authenticated actor, workspace, exact operation-purpose pair, source
versions, and applicable project facts. Pin its exact SHA-256 through the
existing stack configuration, and require the healthy durable policy-audit
sink. No wildcard or blanket ALLOW rule is appropriate. The source-rights
bundle itself does not create policy or authorize a render. Author the exact
source/project attachment policy for the observed initial head and intended
source versions, attach the authorized sources with the existing project CAS,
then read back the committed head and timeline semantic version. Prepare and
pin the applicable render policy from the actual committed source/plan/profile
and source rights, provider identity/version and provenance. Retain the rules
needed for legitimate current readback. Install each approved snapshot with
the existing host configuration; do not predict future revision IDs, weaken
exact conditions, or substitute the integration-test policy override.

The genuine source holder then completes upload/readback, source authorization,
policy and the prepared J18 render in that one authenticated session. The
packaged SDK prepares from the authenticated project revision via
`prepareJ18FinalRenderJob`; show the returned plan and `effectDigest` to the
owner, then call `submitPreparedFinalRenderJob` only after explicit confirmation
of that same digest. Inspect the durable job and download the exact published
result through the SDK. Keep the J18 journey open until this real owner-hosted
result is read back; synthetic fixture or pack registration does not close it.

### J19 quality and canonical project revision path

The DEV-only panel supports source-relative encoding-fidelity runs: those name
the exact source, omit the reference, and measure each candidate against that
source at the same presentation instants. They report independent-reference
improvement as unavailable. J19 may use exact owner-authorized inputs or
publisher-licensed inputs whose license and provenance are represented in the
verified source-license catalog. The J-19 Big Buck Bunny entries identify the
Blender Foundation/Xiph source sequence, selected frame hashes, CC BY 3.0
terms, attribution, and FFV1/H.264 transformations. Current PROCESSING
admission is required for both exact artifact versions; the host checks
matching geometry and presentation instants and binds the reference, source,
objective and measured attempts into the immutable report. This measurement
does not establish first-party ownership. The J18 composition bundle covers
only its two attach/render pairs; it does not grant J19 PROCESSING rights.

For publisher-licensed J19 inputs, use the existing scoped ingester and
registrar workloads and `POST /dev/v1/rights/license-registrations` with the
catalog entry ID and exact uploaded artifact version. The registrar path
validates the selected catalog record and persists a `VERIFIED_LICENSE` /
`PROCESSING` record; keep the upstream publisher, license, attribution, exact
frame hashes, and transformations visible. Do not submit a first-party
`MEDIA_RIGHTS` statement for a third-party licensed source. For other inputs,
the actual holder records truthful exact-version DEV_ONLY `MEDIA_RIGHTS` /
`PROCESSING` attestations through the existing owner workflow and verifies
current admission through the rights-attestation workflow; the quality
runtime checks these through `MediaDevVideoRuntime.admit`. The separate
canonical source-rights `plan`/`apply` command does not create either record.
For comparison alone, do not invent a canonical quality-operation grant or
attach the reference to a project unnecessarily. A generated reference pack
without verified upstream provenance does not supply external rights.

For project apply/undo, the exact original (including a published J18 master
if used) and selected candidate need separate current canonical attachment
records in addition to the applicable PROCESSING attestations. Use the
existing single-operation `source` plan/apply path from [Private development
authorization provisioning](#private-development-authorization-provisioning)
with `--operation media.operation-slice.attach-source-asset` and
`--purpose media.project.source-asset.attach`, and the actual owner facts.
Do not use the J18 authorization bundle merely for J19; preserve any existing
matching record and resolve a conflicting immutable registration through the
supported owner-authorized revision/replacement path. Apply and restore each
need exact source/project attachment policy for their actual observed
revision, head, timeline semantic version and workspace; install and pin the
owner-authorized snapshot before the effect, preserving applicable prior
rules. Never infer rights for a derivative. For undo, the original must
remain currently admitted; removal of a revoked candidate does not require
regranting its PROCESSING right.

The explicit `SELECT_SUCCESSOR` or `DECLINE_SUCCESSOR` action is local-only and
remains the J19 choice result. Applying a selected candidate is a separate,
explicitly authorized user action. For this selected Milestone B batch,
implement and verify the canonical project-owner apply/undo path as required
engineering: apply uses the exact project, timeline, clip occurrence and
current head revision; the project owner checks current write membership,
source-use policy, and current PROCESSING rights for the original and candidate
before its compare-and-set edit. A derived candidate inherits no rights.
Provision only truthful rights for its exact version through the existing
owner workflow. The edit replaces only that clip's source reference. Undo
creates a new authoritative project revision tied to the exact apply receipt
and direct parent revision; a moved head must conflict without overwriting the
newer edit, and current original rights are required to restore the prior
version. The quality lineage head is not project revision authority.

The 2026-12-13 licensed J19 DEV run read back the exact source/reference
versions and report across PostgreSQL/S3 restart. The frozen objective produced
`ABSTAINED` with no positive reference improvement, and the configured
`DECLINE_SUCCESSOR` outcome left the project head unchanged. This satisfies the
task register's genuine terminal-result and fault-suite acceptance; no
quality improvement or project apply/undo is claimed. The PDP-3 journey
contract remains unaccepted. Apply/undo is still a separate explicitly
authorized action if a future run selects an eligible candidate. Read back the
project effect whenever that action is performed.

Use `ORIGINAL_NONHUMAN` with `NOT_APPLICABLE_HUMAN_CONSENT` and an empty
`--consent-decision-id` only for an owner-attested nonhuman source. A
`HUMAN_RECORDING` or `THIRD_PARTY` source requires `REQUIRED` and the actual
source-owner consent decision ID. The command records the supplied reference;
it does not issue consent. Processing still fails closed unless the exact
consent decision is current for the requested purpose and the current policy
allows the operation. The development source-rights record does not assert
legal clearance or production approval. Shared membership and a development
identity do not create source-owner rights or consent.

### First authorized nonhuman creative batch

Use the selected packs in [ENGINEERING-DECISIONS.md](development/ENGINEERING-DECISIONS.md) and the existing [persistent local DEV stack](../deploy/local-dev/README.md). Verify CORE_EXECUTION readiness on the running target. Do not recreate it or treat FULL_PRODUCT=false as a blanket denial. That flag includes native lifecycle store/policy/workspace readiness; direct producer authorization is independently resolved.

**Non-catalog J07 source-holder workflow:** use this only for source material that is not covered by the verified license catalog. The generated `j07-nonhuman-audio-v1` pack is TEST material and is not source-rights evidence. For the Kenney catalog pack, use the automated workflow below.

1. The actual source holder signs in personally through the existing Explorer PKCE flow configured as in the local-stack README (Media proxy 18090). Never request passwords, tokens, private credential files or authorization codes in chat; do not automate credential entry after refusal.
2. Open `http://127.0.0.1:4178/dev-resumable-upload.html`. Select the authorized workspace through the existing host workspace flow as needed. Upload the actual owner-authored or otherwise-authorized clean reference and degraded source as separate stable lineages. Read back exact artifact/version/digest/owner/workspace. A Git hash is not an opaque version ID.
3. The actual source holder uses the existing form to record MEDIA_RIGHTS / PROCESSING-only for each exact version, with their truthful original nonhuman provenance and private restoration/comparison purpose. The existing page verifies exact actor/version/digest/scope and ADMITTED PROCESSING, including uncertain write recovery. Ordinary PROCESSING needs no second-person confirmation; voice/likeness/external delivery retain their distinct requirements. Reauthenticate normally if the session expires.
4. Use existing audio restoration and comparison routes/UI: restore the degraded source, compare exact source/restored against clean reference, verify decoded bytes and independent SNR/clipping, exact original preservation, readback/restart and original fault acceptance. Reuse compatible previously executed faults. The current DEV audio path uses current direct Shared ARTIFACT_DERIVE membership and PROCESSING attestation for exact source versions, not the separate canonical source-rights CLI or native lifecycle policy readiness. Diagnose an actual typed route refusal if one occurs. Do not bypass any route checks.

**Catalog-verified J07/J17 development packs:** use the exact assets and source/license records in the [J07 manifest](../examples/media-reference-pack/j07-licensed-kenney-v1/manifest.json) and [J17 manifest](../examples/media-reference-pack/j17-licensed-kenney-v1/manifest.json) when running the licensed development journeys. The existing `stack.py up` provisions separate OIDC ingester and registrar workloads. The automated journey uses the ingester to upload each selected pack file and the separately scoped registrar to submit its exact artifact version through `POST /dev/v1/rights/license-registrations`. Media resolves the entry from its read-only catalog, checks the prepared digest, tenant/workspace, catalog currentness and permitted purpose, then writes only a `VERIFIED_LICENSE` / `PROCESSING` record. The record keeps the publisher, source holder, license and any required attribution distinct from first-party ownership. This path applies only to exact cataloged bytes and does not grant delivery, voice/likeness or other unlisted uses. It does not require the human source-holder form for these cataloged CC0 inputs.

**Product upload auto-ingestion:** the normal upload-completion path can register a cataloged public-license asset without a caller-supplied rights claim. Configure the standard OIDC verifier (`MEDIA_OIDC_REQUIRED=true` with the deployment's issuer, audience, JWKS URI, tenant claim and permission claims) and durable authorities (`MEDIA_RIGHTS_AUTHORITY=postgresql` and `MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID=postgresql-media-source-authorization`), then mount the read-only catalog at `MEDIA_LICENSE_SOURCE_CATALOG_FILE` and its evidence root at `MEDIA_LICENSE_EVIDENCE_ROOT`. The runtime hashes each referenced evidence file and requires an exact repository-relative catalog reference, exact prepared artifact SHA-256, supported license/version, and catalog-scoped tenant/workspace/purposes. Configure the distinct OIDC workload through `MEDIA_LICENSE_REGISTRAR_SUBJECT`, `MEDIA_LICENSE_REGISTRAR_TOKEN_URL`, `MEDIA_LICENSE_REGISTRAR_CLIENT_ID=media-license-registrar`, and `MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE`; mount the secret as a private file and grant only `media:source-rights:license-register`. The catalog grants `PROCESSING` only, with the exact permitted purposes declared per entry. Do not reuse the DEV registrar or accept license/provenance claims from upload metadata. A nonmatching or out-of-scope upload gets no license record. If an exact catalog match cannot be durably registered, completion returns `503` after the artifact is stored; retrying completion for that same upload reuses the immutable artifact and idempotent rights registration. This upload path uses the existing consent and PostgreSQL source-rights authorities; it does not use the separate canonical source-rights CLI allowlists.

The verified-license resolver currently models only exact `CC0-1.0`, `PDM-1.0`, `CC-BY-3.0` and `CC-BY-4.0` license/version tuples. BY entries require a non-empty attribution field; the trusted catalog must include the full required attribution and changes notice from the source license. NC, ND, SA and other unmodeled license conditions are rejected at catalog load; add support only through the existing rights authority after each condition is represented and tested. The mounted catalog is trusted deployment configuration whose evidence references and hashes must be reviewed before use; the runtime does not infer legal status from an arbitrary URL or from caller-provided provenance.

For non-catalog J17 stems, use the same source-holder workflow and selected profile; the Kenney catalog stems use the automated workflow above. J12/J13 images/textures use existing Studio/SDK intake (the resumable page is audio/video-only), exact version references and authored geometry. Only provision canonical source records with `media-dev-source-rights plan/apply` where an actual operation consumes them, including canonical transcode/project source-use. That command retains its legitimate OIDC/owner/root-managed allowlist, exact purpose and immutable record guards. J20 retains its separate source version, current workload authority and actual provider/profile/destination qualification/approval.

For lifecycle feed and other canonical policy-dependent operations, use the existing local-stack owner policy snapshot/audit installation. Require exact actor, operation, target and applicable source/project facts, a pinned digest and actual operator authorization. Do not use blanket ALLOW, dummy policy, or claim FULL_PRODUCT ready without its actual dependencies. Enable subscriber only after its distinct scope/policy authority is available. This work need not precede independent creative processing.

If the actual owner is unavailable, keep only the affected positive journey open and execute independent engineering. No extra credential path, grant store, approval cycle or evidence framework.

## Health, readiness, and routes

Operational routes are public:

| Route | Meaning | Healthy response |
| --- | --- | --- |
| GET /health, GET /api/v1/health | Overall snapshot | 200 when UP; 503 when DOWN |
| GET /health/live | Process liveness | 200 LIVE |
| GET /health/startup | Startup completion | 200 STARTED; 503 STARTING while composing |
| GET /health/ready, GET /ready | Store/provider/consent readiness | 200 READY; 503 NOT_READY until required dependencies are ready |
| GET /metrics | Runtime JSON snapshot | Includes service, ready, active jobs, and active streams; do not assume a full Prometheus metric schema |
| GET /info | Runtime disclosure/integration labels | Reports service and configured integration state |

Business routes require tenant/principal headers and the route permission:

- Consent: POST/GET /api/v1/consents and GET/DELETE
  /api/v1/consents/{consentId}
- Artifacts: POST /api/v1/artifacts/uploads, GET
  /api/v1/artifacts/uploads/{uploadId}, PUT
  /api/v1/artifacts/uploads/{uploadId}/chunks/{chunkIndex}, POST
  /api/v1/artifacts/uploads/{uploadId}/complete, and GET
  /api/v1/artifacts/{artifactId}
- Jobs: POST/GET /api/v1/jobs, GET /api/v1/jobs/{jobId}, and POST
  /api/v1/jobs/{jobId}/cancel
- Streams: POST /api/v1/streams, GET /api/v1/streams/{sessionId}, POST
  /api/v1/streams/{sessionId}/connect, POST
  /api/v1/streams/{sessionId}/frames/{sequence} with X-Stream-Token, and POST
  /api/v1/streams/{sessionId}/close
- Provider metadata: GET /api/v1/providers

Smoke checks:

    curl -fsS http://localhost:8093/health/live
    curl -fsS http://localhost:8093/health/ready
    curl -fsS http://localhost:8093/health
    curl -fsS http://localhost:8093/metrics

## Local SLO/objectives and alerts

The service contract does not declare production availability, throughput, or
latency SLOs. Local objectives are the implemented safety invariants:

- liveness is HTTP 200 and readiness is 200 only when selected stores,
  providers, and required consent dependencies are ready;
- uploads never finalize without sequential size/hash verification;
- jobs have bounded concurrency, leases, timeouts, and explicit terminal or
  unknown-cancellation state;
- streams preserve token identity, lease validity, sequence acknowledgement,
  and bounded buffering;
- consent/privacy checks fail closed and retention maintenance targets both
  metadata and physical objects.

Investigate or alert on:

- liveness failure or startup stuck;
- readiness 503, especially when a durable store, consent authority, or all
  providers are unhealthy;
- upload checksum/finalization conflicts or rising incomplete sessions;
- job lease expiry, restart reconciliation, timeout, failed fallback, or
  cancellation remaining unconfirmed;
- stream reconnect, sequence, buffer, lease, or provider timeout failures;
- consent revocation/privacy purge errors or semantic-redaction absence;
- lifecycle events logged unconfirmed or Event Plane connection failures;
- metrics scraping assumptions that require series not emitted by the current
  JSON /metrics handler.

### Wave 2 signal availability and no-data handling

Validate both checked-in rule files and the alert scenarios from the repository
root with one command:

```sh
pnpm check:monitoring-rules
```

This runs the digest-pinned Prometheus v3.15.1 `promtool` in a constrained,
read-only Docker container. It pulls that exact image on first use, so no
system-wide `promtool` installation is needed. Docker must already be available
to the current user. To use the same wrapper directly, run
`bash infra/monitoring/tests/promtool.sh --version`; it accepts the normal
`promtool` arguments and only mounts the current directory read-only. For a
user-local `promtool` command, install the self-contained wrapper without
administrator access:

```sh
mkdir -p "$HOME/.local/bin"
cp infra/monitoring/tests/promtool.sh "$HOME/.local/bin/promtool"
chmod 0755 "$HOME/.local/bin/promtool"
export PATH="$HOME/.local/bin:$PATH"
```

The rule test file evaluates local Prometheus expressions only; it does not
verify alert delivery, deployment, or the Postgres process-restart scenario.
For a separate opt-in local transport smoke, run:

```sh
RUN_MEDIA_ALERT_DELIVERY_TEST=1 bash infra/monitoring/tests/alert-delivery-smoke.sh
```

The smoke starts a test-only exporter backed by Media's `MediaWorkflowMetrics`
Prometheus registry. A deterministic synthetic provider-profile readiness
observation begins healthy, changes to unavailable, and recovers; Prometheus
scrapes the Media exporter and the unavailable alert must reach the local
Alertmanager receiver and clear after recovery. The quality observation
timestamp remains `NaN`, so the fixture supplies no measured quality. This
proves local exporter-to-receiver wiring only; it does not establish real
provider health or quality, production receiver delivery, or deployment.

The current Media Runtime Prometheus scrape emits durable workflow metrics from
`MediaWorkflowMetrics`: request/event counts, workflow-stage durations, queue
depth, `OUTCOME_UNKNOWN` backlog, overdue job leases, and expired durable
outbox claim leases and unresolved Event Plane append outcomes. Job-store queue/backlog/lease alerts require
`media_workflow_aggregate_store_queries_supported == 1`; the outbox claim alert
requires `media_workflow_outbox_aggregate_store_queries_supported == 1`, and
unknown receipt alerts require `media_workflow_outbox_unknown_store_queries_supported == 1`. An
unavailable query clears only its own gauges to NaN, and its explicit
unavailable alert fires only for a reported `0`. Initial or missing data is
unknown, not a zero backlog and not a healthy provider result. The outbox gauge
counts unacknowledged, non-dead-lettered claims whose stored lease has expired;
`media_workflow_outbox_unknown` separately counts unresolved `OUTCOME_UNKNOWN`
append receipts. It does not estimate total pending-event age or provider health.

Provider readiness and model quality are different telemetry sources. Each
modality gRPC server constructs `AudioVideoHealthService` with required provider
checks; gRPC Health `Check`/`Watch` and its HTTP health sidecar reflect startup,
provider readiness, and drain state. The shared gRPC server lifecycle exports
the low-cardinality Prometheus gauge
`av_service_readiness{service="stt|tts|vision|multimodal"}`: `1` means the
server is serving and required provider checks are healthy; `0` means it is not
ready. Modality-specific provider-not-ready alerts fire only when an observed readiness
value is `0`; an absent or NaN series does not trigger those alerts. `SttProviderNotReady`,
`TtsProviderNotReady`, `VisionProviderNotReady`, and
`MultimodalProviderNotReady` use the bounded modality value as their fixed
`component` label and do not identify a configured provider. Public health
bodies remain coarse process/readiness signals. `GET /api/v1/providers` requires tenant and
principal headers and returns provider IDs and capability profiles, without
exposing private health details. The shared gRPC interceptor chain emits bounded
per-method call counts, final gRPC status, and duration to the sidecar
`/metrics` endpoint. It creates an OpenTelemetry server span per call when an
SDK or agent is configured; only W3C trace context is extracted, and request
metadata/baggage are not added to spans. No admitted model-quality or
provider-cost series exists, so no provider-quality regression or cost alert is
defined. An unadmitted provider or a missing quality series is
`NOT_ADMITTED` / `NO_DATA`; operators must not turn that into a zero, a passing
readiness claim, or permission to dispatch.

### gRPC role authorization

Protected Media RPCs require an exact `av:user` or `av:admin` role in the
signature-verified JWT claims. Caller-supplied `x-roles` metadata is ignored.
The auth-gateway validation response currently carries identity and tenant but
no roles, so requests accepted only through that fallback have no RBAC grants
and protected RPCs fail closed. The registry has explicit role entries for
16 of the 45 RPCs declared by the STT, TTS, Vision, and Multimodal service
descriptors. The remaining 29 are denied until their exact service/method role
policy is mapped, including Vision `ResolveSourceFrame`; handler and generated
client parity do not establish authorization. This is partial source-backed
coverage, not full 45-RPC RBAC coverage. Only standard gRPC Health `Check` and `Watch` are exempt from
application RBAC.

The public gRPC Health `Check` and `Watch` responses contain only the coarse
`SERVING`/`NOT_SERVING` status; the requested service name does not return
dependency names, exception messages, model paths, tenants, or credentials.
Readiness checks default to a 250 ms total deadline and can be configured up to
5 seconds. A slow, failed, or saturated check fails closed as `NOT_SERVING`;
do not increase the deadline as a substitute for restoring a slow dependency.

The gRPC service targets in `prometheus.audio-video.yml` scrape each
`HealthMetricsServer` sidecar at its configured `AV_HEALTH_PORT`; deployment
templates set STT/TTS/Vision/Multimodal ports to 8090/8091/8092/8093. The file
describes internal diagnostic targets and does not admit production
monitoring. Before relying on those rules, verify the intended targets are
deployed and that gRPC call series are present; absent series are not evidence
of a healthy model. The latency thresholds in candidate rules are not approved
reference-host budgets or model-quality claims.

The test-only `MediaResourceProfileHarness` records the JVM version, OS,
architecture, processor count, heap/thread samples, process RSS samples, sampled
open file descriptors, the process file-descriptor limit, and readable Linux
cgroup-v2 memory, CPU, and process limits. Linux RSS is sampled from
`/proc/self/status`; macOS RSS is sampled with `ps` every 250 ms. The process
open-file-descriptor count shares that 250 ms sampler; both descriptor readings
describe the current JVM process, not child processes such as FFmpeg. The
reported RSS and descriptor peak are maximum observed samples, so shorter
workloads may miss transient peaks. RSS is total resident process memory, not
native-only memory or a worker-isolation limit. An unavailable descriptor or
cgroup value is emitted as `NOT_MEASURED` with its reason; host processor count
is not substituted for a CPU quota. GPU, native allocator, network,
FFmpeg-child, and model-specific values remain `NOT_MEASURED` until an owning
probe exists. The platform-matrix JSON separately records the Docker limit
arguments for its Linux test lane. These fixtures do not measure real model
throughput or qualify a provider.

Provider profile readiness exports the source-reported status and check time by
bounded provider/model revision labels. Degraded, unavailable, and checks older
than five minutes have modality-scoped alert rules. Quality freshness remains
unknown (`NaN`) until an admitted provider supplies a measured observation;
fixture quality alerts do not represent a live model result.

For privacy-safe triage, use public liveness/readiness and
`av_service_readiness` only for a yes/no signal.
Scrape Prometheus text from `/metrics` with an explicit `Accept` header:
`text/plain; version=0.0.4` returns Prometheus text format 0.0.4, while
`application/openmetrics-text; version=1.0.0` returns OpenMetrics 1.0. Use
an explicit format rather than treating the default JSON response as a metric schema. Use
the existing authenticated provider metadata route for IDs/capability profiles.
Do not put tenant, principal, request, media, voice, face, token, model, or
provider identifiers in alert labels or copy media content into alert
annotations. If provider or quality detail is needed, keep dispatch closed and
handoff the missing telemetry source to the service owner; the current routes
do not expose a private provider-health dashboard.

For a modality readiness alert, follow its fixed `component`: check that
service's public readiness and lifecycle state, then review only that service's
existing provider configuration and redacted service diagnostics. Do not print
credential values, endpoint query strings, model paths, request content, or
tenant identifiers while triaging. Restore the configured dependency or keep
the service out of traffic until readiness recovers. The current readiness
metric does not identify which provider check failed. The exporter exposes a
quality-observation timestamp only when an admitted source records a measured
observation; the current fixture leaves it unknown (`NaN`), and no admitted
quality/regression source exists. The readiness alerts do not establish output
quality or production alert delivery.

The corresponding `*ReadinessTelemetryMissing` warning fires only when a
modality scrape target remains reachable while its readiness series is absent
for two minutes. This is a missing/stale status signal: treat provider state as
unknown, inspect scrape and metrics registration, and do not infer provider
failure, `NOT_ADMITTED`, or quality degradation from the alert. A reported zero
continues to drive the modality's `*ProviderNotReady` alert; absent/NaN provider
quality remains `NO_DATA` / `NOT_ADMITTED` and has no quality alert.

The corresponding `*ReadinessTelemetryInvalid` warning fires when the target
is reachable and the readiness gauge is present as NaN for two minutes. NaN is
invalid readiness telemetry, distinct from an absent gauge or an observed zero;
provider state remains unknown. Repair metric instrumentation and do not change,
open, close, or reroute traffic based on this warning.

## Degradation, recovery, and actionable runbook

1. Check lifecycle. Run liveness, startup, readiness, health, and metrics.
   Record profile, store IDs, provider IDs, active counts, and degradation
   state without copying media bytes or tokens.
   Treat a missing provider/quality series as `NO_DATA`/`NOT_ADMITTED`; the
   current public health routes do not provide detailed provider health.
   If `*ReadinessTelemetryMissing` fires while the scrape target is up, repair
   the scrape or readiness metric registration first. Do not use missing status
   as evidence to open, close, or reroute provider traffic.
   If `*ReadinessTelemetryInvalid` fires, repair the invalid readiness metric;
   NaN is unknown provider state and must not drive traffic changes.
2. If not ready, verify selected artifact/job/stream stores, PostgreSQL/S3
   credentials and endpoints, provider endpoint/token/region/retention, and
   consent authority readiness. Restore dependencies before reopening traffic.
3. If uploads fail, inspect the upload ID and recorded chunk indexes/hashes;
   verify sequential ordering and configured size limits. Do not mark an
   artifact complete manually without a full digest check.
4. If jobs fail or time out, inspect job lease and provider outcome. Use a
   provider fallback only when the provider declares it safe. After restart,
   reconcile OUTCOME_UNKNOWN work instead of blindly resubmitting unknown
   external operations.
5. If cancellation is unconfirmed, preserve the cancellation outcome and
   verify provider truth before retrying or erasing data. A requested cancel is
   not a confirmed cancel.
6. If streams degrade, verify the token, tenant/principal, lease, expected
   sequence, and buffer bound. Reconnect with a valid lease or close/reopen;
   never bypass sequence or backpressure checks.
7. If consent/privacy fails, stop the affected provider path, restore or
   revoke consent according to policy, rerun maintenance, and verify both
   metadata and object removal. Missing semantic-redaction capability is a
   fail-closed condition when redaction is required.
8. If lifecycle publication fails, keep Media's local/durable state as the
   source for recovery, restore Event Plane connectivity, and reconcile the
   unconfirmed event. Local publication has no durable queue; production-like
   operation must use the configured durable queue-and-retry adapter and must
   not expose a lifecycle event until the queue write is durable.
9. Restart only when needed. Send SIGTERM and wait for clean shutdown;
   remember that local in-memory job/stream state does not survive restart.
10. Verify recovery with the focused tests in TESTING.md and repeat the health
    checks before returning traffic.

## Durable lifecycle outbox replay and dead-letter handling

This section documents the current `media_processing_lifecycle_outbox`
implementation. It provides at-least-once delivery for eligible pending rows;
it is not exactly-once, and it has no operator replay API for dead-lettered
rows. Consumers must be idempotent on the stable event ID and treat redelivery
after a broker-acknowledged send as normal operation.

The repository still contains two outbox generations, and the deployed active
writer and production cutover have not been verified. This section does not
establish which publisher is canonical in a deployment or authorize running a
second Media writer against shared state. Until the E01 ownership decision and
M08 cutover evidence are complete, apply this as the behavior of the local
`media_processing_lifecycle_outbox` source only, not as a production replay or
cutover procedure.

- State and outbox rows are written in the same transaction as the Media state
  transition. A crash after commit but before broker send, or after broker ACK
  but before the publication row is acknowledged, causes redelivery on the next
  claim. No manual re-emission is required and none should be fabricated.
- Publication claims are leased and fenced. Only one publisher/writer may be
  active; never run a second runtime instance against the same outbox.
- Failed publications retry with bounded backoff until the retry budget is
  exhausted, after which the event is dead-lettered rather than blindly retried.
  A growing dead-letter set is an alert condition.
- `OUTCOME_UNKNOWN` rows remain quarantined from normal publication. When the
  optional Event Plane bridge is ready, a dedicated bounded reconciliation
  worker runs separately from the normal publication drain and performs exact
  GET-only receipt checks. It acknowledges a row only after the publisher
  validates the immutable event identity and receipt; an absent, unavailable,
  malformed, or mismatched readback stays unresolved for a later probe. This
  path never POSTs or rearms a row. Other dead-letter reasons remain terminal
  until an owner-approved recovery procedure exists. Do not reset database
  fields or edit payloads to force delivery. Use the unknown-outcome gauge and
  alert to track unresolved rows, and reconcile downstream state from the
  durable Media source of truth where an authorized read path exists.
- Do not edit, delete, or synthesize outbox rows by hand to force delivery.
  If Media local/durable state and Event Plane diverge, reconcile from the
  durable Media state as the source of truth and record the discrepancy.

## Source-valid operational contract

The Level-A contract is resolved against the canonical Media Prometheus rules
and the registered package command:

- SLO: `slo:media-availability`
- SLO: `slo:media-latency`
- Alert rule: `alert:MediaServiceDown`
- Alert rule: `alert:MediaSLOAvailabilityBreach`
- Runbook command: `command:check:focused:media`

### Ledger projection uncertainty

`RunLedgerProjection` treats a store exception as an unknown write outcome and
blocks later writes for that run until a trusted readback returns the exact
record. A store may report `StoreNotDispatchedException` only when it can prove
that no write was attempted; that case remains retryable. This fence exists
only in the current process. Cross-process and restart safety require a durable
Data Cloud ledger claim or compare-and-set contract and are not established by
this adapter.
