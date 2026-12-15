# Private local Media DEV

This package creates one isolated, persistent local Docker Compose target. It reuses the existing Media Keycloak realm and the Shared Auth Gateway Compose file, databases and migrations. It never starts a remote Compose context, publishes database ports, removes named volumes, or prints generated credentials.

Private S3 storage runs [PGSTY Silo](https://github.com/pgsty/silo), a maintained MinIO-compatible fork, pinned to the multi-architecture image digest `docker.io/pgsty/silo@sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329`. Silo preserves the S3 API, `MINIO_ROOT_*` configuration, and `/minio/*` routes used by this target. The previously selected MinIO community image now returns HTTP 401 from Quay.

## Build once

On the Linux worker, install Shared Auth Gateway and Media together from the Media checkout (JDK 27, offline):

```sh
python3 deploy/local-dev/stack.py gradle install
```

The managed worker must have exclusive write access to its checkouts. Give raw Gradle, IDE and CI jobs separate writable copies of **all** composite roots (or mount managed roots read-only). Never bind a managed sibling or its outputs into an independent job writable. The portable wrapper does not enforce host filesystem permissions. On the shared checkouts use `stack.py gradle help`, `build` (launcher), `install`, `clean` (runtime integration), or `source-rights-installed` with the [disposable inputs](../../integration-tests/README.md#installed-source-rights-command). The runner accepts fixed operations only.

## Initialize and start

For an existing target use `status` then `up`, skipping `init`. For owner-authorized rights work set `MEDIA_RIGHTS_DEV_ENABLED=true`, `MEDIA_OIDC_REQUIRED=true`, `MEDIA_DEV_IDENTITY_ENABLED=false` in the private target `.env` before `up`. Use the actual owner's PKCE session and current membership.

If both native Docker and Docker Desktop are installed, `status` only sees the selected daemon. Check `docker context ls` and each local context's `docker --context NAME ps` for port ownership. Match the running project's Compose name and mounted certificate directory to the existing state. Before running stack commands, set `DOCKER_CONTEXT` and `MEDIA_LOCAL_DEV_HOME` together to the context and exact state directory for the same target; do not mix values from separate installations. For example, substitute the context and state directory that own the target:

```sh
# Replace both values with the exact context and absolute state directory for one existing target.
export DOCKER_CONTEXT=default
export MEDIA_LOCAL_DEV_HOME=/absolute/path/to/existing/target
```

`status` verifies the selected target before listing containers. If target verification fails, it refuses to list a possibly empty or mismatched target and exposes the reason, including missing or unsafe state metadata and port-binding mismatches. It does not switch contexts or state directories automatically. `up` checks loopback availability for ports the selected project does not already own.

```sh
python3 deploy/local-dev/stack.py init \
  --new-local-target --shared-root ../ghatana-shared
python3 deploy/local-dev/stack.py up --shared-root ../ghatana-shared
python3 deploy/local-dev/stack.py owner \
  --username media-owner --tenant media-local --shared-root ../ghatana-shared
python3 deploy/local-dev/stack.py lifecycle-subscriber \
  --owner-username media-owner --shared-root ../ghatana-shared
```

Initialization writes a new target beneath `~/.local/share/ghatana-media-local-dev` (override with `--state-dir` or `MEDIA_LOCAL_DEV_HOME`). Files and private directories are owner-only. Initialization is one-shot; it refuses to overwrite existing credentials, certificates, Compose project identity or database binding. `up` pins the actual PostgreSQL system identifier and DB leaf certificate in a signed local binding before Shared membership provisioning can run. If either identity changes, it fails closed. Keep the target directory with its volumes for later sessions.

When a host has more than one Docker context or local target directory, select both for every target command. `DOCKER_CONTEXT` selects the local Docker daemon; `MEDIA_LOCAL_DEV_HOME` selects the private target state and Compose project. For example: `DOCKER_CONTEXT=<local-context> MEDIA_LOCAL_DEV_HOME=<private-target-dir> python3 deploy/local-dev/stack.py status`. `status` checks that the selected Compose project owns its published ports and fails closed on a mismatch. Do not infer the target from the current Docker context alone.

Fresh owner membership includes the exact canonical job-submit and multimodal-analysis scopes alongside the existing project/upload scopes. The multimodal-analysis scope is `media.operation.multimodal-analysis.v1`, required by the grounded-answer operation. An existing owner created with an earlier scope set can be updated with `stack.py owner --username media-owner --tenant media-local --update-shared-scopes`; this appends an immutable Shared membership revision using compare-and-set, keeps the original expiry, and verifies the exact readback. A normal `owner` invocation replays its saved request and does not widen an existing membership.

The local realm adds the claims asserted by Media's existing first-use path: `aud=ghatana-media`, `purpose=workspace-membership`, `tenantId`, `tenant_id`, `nbf` and Keycloak's `jti`. The `media-job-worker` confidential service account is scoped to `aud=ghatana-media-workloads`, `purpose=media-job-worker`, `tenant_id=tenantId=media-local` and realm role `media:job:execute`; startup verifies an actual client-credentials token and pins the service-account subject in private Shared configuration. Its client secret is mounted read-only at `/run/secrets/media-job-worker-client-secret` and supplied by `MEDIA_JOB_WORKLOAD_CLIENT_SECRET_FILE`. Media obtains tokens through the internal TLS proxy `https://shared-https:9443`; Shared Auth Gateway uses the same internal HTTPS endpoint for JWKS, and both JVMs trust only the generated local CA via read-only PKCS12 truststores. The TLS proxy port is not published to the host.

The ordinary product upload-completion path also has a distinct `media-license-registrar` client. `stack.py up` provisions its private per-target secret, only the exact `media:source-rights:license-register` and `media:source-rights:license-revoke` roles, `media-local` tenant binding and fixed service-account subject, then verifies the client-credentials token before starting Media. The runtime receives the existing read-only verified-license catalog/evidence and durable PostgreSQL rights authorities. It registers only exact catalog byte matches and their listed PROCESSING purposes; revocation is limited to the matching exact catalog entry and artifact version, and read back from the rights authority. This client is separate from the broader DEV source-holder registrar and cannot grant project/upload access. The secret is mounted read-only at `/run/secrets/media-product-license-registrar-client-secret`.

### Local owner sign-in with PKCE

After `up` and `owner` complete, run the Explorer against this target with the stack-specific Keycloak issuer and Media proxy port:

```sh
MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT=18090 \
VITE_MEDIA_OIDC_ISSUER=http://127.0.0.1:18180/realms/ghatana-media \
VITE_MEDIA_OIDC_CLIENT_ID=ghatana-media-explorer \
pnpm --filter @ghatana/media-experience-explorer dev
```

Open `http://127.0.0.1:4178/dev-project-timeline.html` and use its configured OIDC sign-in. The browser exchanges authorization code with PKCE S256; the Explorer never asks for a pasted bearer token and keeps the short-lived access token in memory only. If the identity provider requires login, use the owner account in the private credential file named by `stack.py owner`; credentials stay at the identity provider and are never copied into the Explorer or a command line. The imported public Keycloak client has only loopback Explorer redirects and disables implicit and password grants. The `MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT=18090` override is required because the Explorer's default `8093` proxy is for a separate local launcher, while this Compose target publishes Media on `18090`.

The lifecycle subscriber has a separate `media-lifecycle-subscriber` client and secret. Its explicit provisioning command uses the existing owner's workspace request and the target-bound Shared membership administrator to stage exactly `media.operation.lifecycle-events.checkpoint.ack.v1`, `media.operation.lifecycle-events.checkpoint.read.v1`, `media.operation.lifecycle-events.projection.apply.v1`, and `media.operation.lifecycle-events.read.v1`. It does not grant terminal-job readback or job execution. The command validates the current owner and subscriber membership readbacks, but leaves the subscriber disabled and its workspace unset in `.env`. To configure an owner-provided policy snapshot, set `MEDIA_POLICY_SNAPSHOT_HOST_PATH` to its absolute host file path and `MEDIA_POLICY_SNAPSHOT_SHA256` to its lowercase SHA-256 in the private `.env`; `stack.py up` accepts only an existing regular non-symlink file no larger than 1 MiB whose digest matches. When configured, Compose mounts it read-only at `/run/media/owner-policy-snapshot.json` and forwards that path and digest to Media. Both values are required before the subscriber can be enabled. The existing target remains disabled by default, and runtime startup also requires a healthy durable policy-audit sink; Media's provider and V070 readiness check enforce that condition. The protected projected-token file remains an alternative, mutually exclusive token source once the policy inputs are wired.

### Optional J-22 receiver configuration

The managed local target initializes delivery receiver settings as disabled and empty. `stack.py up` adds missing defaults to an older target's owner-only `.env` without replacing existing values. An absent receiver does not block unrelated local Media startup. Configuration is consumed only when an authorized operator explicitly enables `MEDIA_DELIVERY_DEV_ENABLED` and supplies a receiver URL.

Only configure a receiver after its owner has provisioned its loopback endpoint, receiver identity, permitted tenant list, revocable upload credential, and independent ACK-signing key. Put those exact owner-provided values in the existing private target `.env`; do not generate or reuse Media credentials as receiver credentials. The credential and key use fixed `secret:env:` references so Compose passes only the explicit receiver variables from this private file:

```dotenv
MEDIA_DELIVERY_DEV_ENABLED=true
MEDIA_DELIVERY_DEV_RECEIVER_URL=http://127.0.0.1:PORT
MEDIA_DELIVERY_DEV_RECEIVER_IDENTITY=OWNER_PROVISIONED_ID
MEDIA_DELIVERY_DEV_RECEIVER_CREDENTIAL_REFERENCE=secret:env:MEDIA_DELIVERY_DEV_RECEIVER_CREDENTIAL
MEDIA_DELIVERY_DEV_RECEIVER_CREDENTIAL=OWNER_PROVISIONED_CREDENTIAL
MEDIA_DELIVERY_DEV_RECEIVER_ACK_KEY_REFERENCE=secret:env:MEDIA_DELIVERY_DEV_RECEIVER_ACK_KEY
MEDIA_DELIVERY_DEV_RECEIVER_ACK_KEY=OWNER_PROVISIONED_ACK_KEY
MEDIA_DELIVERY_DEV_RECEIVER_TENANTS=OWNER_AUTHORIZED_TENANT_IDS
MEDIA_DELIVERY_DEV_RECEIVER_TIMEOUT_MS=15000
MEDIA_DELIVERY_DEV_DISPATCH_LEASE_MS=300000
```

Replace the example values with values supplied through the receiver owner's protected provisioning channel. `PORT` must be a reachable loopback receiver port in the Media process network namespace. The URL must be a bare `http://` loopback origin; public or non-loopback destinations, URL credentials, non-root paths, queries and fragments are rejected. The receiver identity must be a bounded opaque ID, and the comma-separated tenants must be exact authorized tenant IDs. The ACK key must be at least 16 bytes. Credential and key values must contain only ASCII letters, digits, `.`, `_`, `~`, `+`, `/`, `=`, and `-` so Compose does not reinterpret them. Keep the `.env` file at mode `0600` inside the mode `0700` target directory. Do not put these values in shell commands, logs or chat.

`MEDIA_DELIVERY_DEV_ENABLED` defaults to `false`. Receiver configuration remains inert when delivery is disabled or no URL is present. If delivery and a URL are configured, `stack.py up` fails closed for malformed loopback URLs, incomplete identity/tenant bindings, missing referenced secrets, or out-of-range timeouts. The existing Media delivery runtime retains its current authentication-mode guard: enabling delivery in this local PKCE/OIDC target still fails because it does not enable `MEDIA_DEV_IDENTITY_ENABLED`. This wiring does not change that auth requirement or establish real receiver authorization, a destination ACK, recipient readback or J-22 acceptance. The configured receiver values and an actual receiver ACK are still required before J-22 can close.

The Media runtime image is local and includes pinned Alpine FFmpeg and Socat packages. It mounts the already-built launcher distribution read-only and stores durable project/job state in PostgreSQL and S3. The DEV_ONLY timeline adapter requires a loopback PostgreSQL URL, so the Media entrypoint runs a private bridge on container loopback `127.0.0.1:15432` to the isolated Compose database; no extra host port is published. Timeline access uses a dedicated database role with `CONNECT` and `CREATE` on the Media database and a distinct random password. Its loopback TLS connection validates the private local CA; the primary Media database connection continues to validate both CA and `db` hostname.

| Service | Loopback endpoint |
| --- | --- |
| Keycloak | `http://127.0.0.1:18180` |
| Shared Auth Gateway | `https://127.0.0.1:18443` |
| Media | `http://127.0.0.1:18090` |
| Private S3 API | `http://127.0.0.1:19000` |

PostgreSQL and the Silo console are not published. PostgreSQL, Keycloak and Silo use target-named persistent volumes. `down` stops containers and networking while retaining those volumes.

## Run focused managed checks

Only the exact allowlisted selectors are accepted. The runner uses JDK 27, an interprocess Gradle lock, the existing source composite, and checks the selected JUnit report for at least one test and zero skips, failures or errors. It is offline by default. If a declared plugin or dependency is missing from the local cache, add `--online` to a fixed `gradle` operation or test selector to resolve only the dependencies declared by that build; run the verification offline after the cache is populated. This does not permit arbitrary Gradle tasks.

The manifest-backed journey selectors use the same managed runner. For example, `python3 deploy/local-dev/stack.py test J-08` validates the exact J-08 selectors against the canonical journey manifest and task register, runs them in the FULL source composite under the runner lock, then validates every selected class/method report for fresh, non-skipped passing results. `J-01` through `J-30` are accepted; arbitrary Gradle class and method filters are rejected.

The runner locks the Media and sibling checkout directories themselves in canonical order, including symlinked siblings. It waits for the single-use Gradle process and orphaned writers, then validates the exact JUnit report before unlocking. An interrupt or timeout can therefore take longer than the client timeout. Do not forcibly kill the supervising worker while writers remain.

```sh
python3 deploy/local-dev/stack.py test first-use
python3 deploy/local-dev/stack.py test J-08
python3 deploy/local-dev/stack.py test j07
python3 deploy/local-dev/stack.py test j17
python3 deploy/local-dev/stack.py test j18-canonical
python3 deploy/local-dev/stack.py test verified-license-ingestion
python3 deploy/local-dev/stack.py test verified-license-ingestion-unit
python3 deploy/local-dev/stack.py test dubbing-stale-alignment
python3 deploy/local-dev/stack.py test j12
python3 deploy/local-dev/stack.py test j13
python3 deploy/local-dev/stack.py test source-rights
python3 deploy/local-dev/stack.py test events
python3 deploy/local-dev/stack.py test workload-delegation
python3 deploy/local-dev/stack.py test http-contract-parity
python3 deploy/local-dev/stack.py test http-declared-route-parity
python3 deploy/local-dev/stack.py test postgres-consent-authority
python3 deploy/local-dev/stack.py test storyboard-planner
python3 deploy/local-dev/stack.py test storyboard-http
python3 deploy/local-dev/stack.py test postgres-storyboard-authority
python3 deploy/local-dev/stack.py test storyboard-render
python3 deploy/local-dev/stack.py test storyboard-render-binding
python3 deploy/local-dev/stack.py test timeline-contracts
```

The ordinary Gradle `test` task excludes tests tagged `soak`, so normal focused runs do not wait for the full-day PKCE profile.
Use `first-use-soak-smoke` for its 90-second token-refresh/restart check and `first-use-soak-setup` for the one-hour-token setup
check during development. Reserve `first-use-soak` for final pre-release qualification on a frozen release candidate; it is
not a development gate or prerequisite for independent feature work. The local runner sends these selectors to the separate
`integrationSoakTest` task. The 24-hour duration checks repeated expiry and a midpoint restart; it is not a Media runtime
feature requirement.

`storyboard-render` exercises the existing J-09 PostgreSQL/S3/FFmpeg renderer and its source-rights, no-fake-readiness, stale-edit, replay, and restart fault paths with isolated test fixtures. It does not grant DEV source rights or admit the persisted ScenePlan renderer.

`storyboard-render-binding` runs the focused launcher HTTP test for exact persisted ScenePlan binding, authored STORY interval and explicit layer-order preservation. Its positive rendering case uses a clearly labeled TEST_ONLY in-process authority fixture and is not a real source-rights grant; the test then denies a retry and verifies no additional source reads or output registration. The separate unavailable-authority test also verifies zero reads and registration.

For an uncached declared dependency, append `--online` to that exact selector, for example `python3 deploy/local-dev/stack.py test http-contract-parity --online`; the same managed checkout lock and JUnit freshness checks still apply.

The workload-delegation selector exercises durable Shared authority across revocation, restart, and replay.

Source-rights provisioning remains disabled unless a host administrator installs a root-owned exact-target allowlist readable by the local Media UID/GID, with root-owned non-writable parent directories. Its single `media.dev.source-rights-target-allowlist.v1` target must bind `db:5432/media_<target-id>` to `http://minio:9000`, bucket `media-local-<target-id>`, and prefix `media-runtime`. To enable it, set `MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_HOST_PATH` in the private target `.env`; `stack.py up` validates the target and mounts it read-only. The file is never generated, and an absent path leaves unrelated DEV startup unchanged. Owner setup grants only the explicitly listed project, artifact, job and source-rights route roles plus finite workspace scopes; it does not grant `media:job:reconcile` or `media-operator`.

The private stack enables the existing DEV_ONLY Media rights-attestation store. A caller must still authenticate, read the exact artifact version, and submit its own statement; startup and owner provisioning do not create source-rights or `MEDIA_RIGHTS` attestations.

Inspect or stop only this target with `stack.py status` and `stack.py down`. There is deliberately no volume-delete command.
