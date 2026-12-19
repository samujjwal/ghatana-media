# Private local Media DEV

This package creates one isolated, persistent local Docker Compose target. It reuses the existing Media Keycloak realm and the Shared Auth Gateway Compose file, databases and migrations. It never starts a remote Compose context, publishes database ports, removes named volumes, or prints generated credentials.

Private S3 storage runs [PGSTY Silo](https://github.com/pgsty/silo), a maintained MinIO-compatible fork, pinned to the multi-architecture image digest `docker.io/pgsty/silo@sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329`. Silo preserves the S3 API, `MINIO_ROOT_*` configuration, and `/minio/*` routes used by this target. The previously selected MinIO community image now returns HTTP 401 from Quay.

Media requests SSE-S3 for upload chunks. The managed stack generates a private
`secrets/media-minio-key` once per target and pins its digest in `target.json`.
Back up this file securely with the target state. Restore the original key
when recovering its data volume. A replacement cannot decrypt existing objects.

## Build once

On the Linux worker, install Shared Auth Gateway and Media together from the Media checkout (JDK 27, offline):

```sh
python3 deploy/local-dev/stack.py gradle install
```

Managed `gradle install` writes to `launcher/build/managed-install/launcher`,
leaving the legacy `launcher/build/install/launcher` mount untouched. For an
initialized target, it also stages and selects a coherent
launcher, license catalog and evidence snapshot. The installed launcher itself
must load and verify the exact catalog before selection changes. A failed check
leaves the previous selection intact. No running service is restarted by staging.
For an already built managed output, use `stack.py stage-runtime` with the
same `--state-dir` and `--shared-root` as the target. Managed `up` and Media
recreation reuse the selected snapshot. An existing target without a selection
is staged once before startup or recreation.

To restore a previously staged pair, use `stack.py select-runtime <digest>`,
then perform the managed Media recreation. Selection alone leaves the running
service unchanged. Keep the target's `runtime-candidates` directory with its
private state. A changed snapshot fails validation before recreation. Changes to
the checkout catalog take effect only after staging a compatible installed
launcher and recreating Media.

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

### Separate local capacity target

For a second target, set `MEDIA_LOCAL_DEV_PORT_OFFSET` to an unused offset before `init` and retain it for every command against that state directory. For example, offset `10000` publishes Media, Keycloak, Shared HTTPS and S3 on `28090`, `28180`, `28443` and `29000`. The database leaf binds the issuer and offset through the signed target binding. Existing targets retain their default ports.

For a new isolated target that needs only core execution, set `MEDIA_DOCUMENT_INTELLIGENCE_ENABLED=false` and clear `MEDIA_DOCUMENT_INTELLIGENCE_ENDPOINT` in its private `.env` before startup. `up --reuse-images MEDIA_IMAGE_ID AUTH_IMAGE_ID` pins two existing local image IDs and skips builds for this target. It requires a nonzero offset and must be selected before the target database is initialized. Subsequent starts retain the pins. The normal startup path remains available without this option.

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

### Protected inputs for installed journeys

Use the selected target’s private environment and owner sign-in above. Supply the
absolute path of the owner-issued Shared policy in `MEDIA_POLICY_SNAPSHOT_HOST_PATH`
and its matching lowercase SHA-256 in `MEDIA_POLICY_SNAPSHOT_SHA256`. A workspace
membership alone cannot authorize source processing. Each grant must bind the
tenant, principal, workspace, exact immutable artifact version and digest, operation,
purpose, provider, retention and expiry consumed by that operation.

- For captions, Studio and version-specific review, assign a real reviewer to the
  committed subject and revision. The reviewer must inspect that version and record
  the decision. A later revision requires its own decision.
- For narration, dubbing and synthesis, supply the applicable voice, language,
  model and use rights. Bind FILE narration approval to the exact clip and credit.
  For the multitrack master, the project owner must supply the original `ov-1`
  PNG, attribution and placement along with lawful narration.
- For private delivery, bind EXTERNAL_DELIVERY to the approved destination and
  exact reviewed version. Configure the independent receiver below. Spatial delivery
  also requires the approved coordinates, clock, viewer and output profile.
- For capture and provider measurements, supply the authenticated physical source,
  clock epoch, live consent, approved model and annotated reference data. Keep
  Common Voice access under the accepted corpus terms. Run the prescribed load
  tiers on their named host profiles only.

- For J-23 and J-29, the device custodian must qualify non-extractable browser
  key storage and supply the selected capture device, source version, clock and
  recovery authority. A browser refusing key export tests only one property.
- For J-25, the authenticated Tools server operator must bind the verified user
  and workspace to the authorization decision and install the Media service
  behind the Tools interceptor. Follow the [adapter contract](../../adapters/agent-tools-media/README.md).
  The capture listener cannot supply that authority.
- For archived exports, the retention custodian must designate immutable storage,
  read access and retention period. Verify all 42 exported digests after upload
  and migrate consumers before requesting removal. Keep the source copies until
  removal is explicitly approved.

Keep credentials, reviewer decisions and signing keys out of source control and
test fixtures. The transcode and reconciliation roles are described separately below.

### Optional private speech gRPC listener

The isolated DEV launcher can host the canonical STT and TTS bindings on a
separate mTLS listener. Set `MEDIA_DEV_SPEECH_GRPC_PORT` in the target's private
`.env` and provision `media-speech-grpc-trust-roots.pem`,
`media-speech-grpc-server-cert.pem` and `media-speech-grpc-server-key.pem`
in its private `secrets/` directory. The stack mounts these files read-only and
does not publish the port. The server key must be private to its owner.

The listener also requires the existing OIDC configuration, durable speech
ledger and workspace selection store. Each call still requires the Shared gRPC
identity and matching Media OIDC bearer. The listener is disabled when the
port is absent and fails startup on partial configuration. Direct launcher
deployments can supply the port and the three absolute certificate paths as
`MEDIA_DEV_SPEECH_GRPC_TRUST_ROOTS`, `MEDIA_DEV_SPEECH_GRPC_SERVER_CERT` and
`MEDIA_DEV_SPEECH_GRPC_SERVER_KEY`.
Transport availability does not establish model qualification or voice rights.

### Optional J-06 grounded models

On the recovered Linux x86_64 target, set `MEDIA_DEV_GROUNDED_MODELS_ENABLED=true`
in its owner-only `.env` together with `MEDIA_DOCUMENT_INTELLIGENCE_ENABLED=true`
before running the managed `up` command. The opt-in profile checks the installed
manifests and Whisper executable under `~/.local/share/ghatana-media`. It uses
the existing Python 3.12 vision environment, Florence and Qwen model directories,
Whisper large-v3-turbo, and the exact local DI image ID. All host inputs mount
read-only. No model download or production admission occurs.

The sidecar shares Media's loopback namespace. Its bearer token stays in the
private target's `secrets/vision-token` file and is loaded at startup. Reserve
two CPUs and up to 20 GiB of unswapped RAM for vision in addition to Media,
Whisper and DI. Startup checks the Whisper CLI and authenticated CPU health.
These checks do not establish successful inference, source permission, model
quality, or owner access to the multimodal operation.

Qwen loads lazily by default. To load the verified model before a CPU run,
use `python3 deploy/local-dev/stack.py warm-qwen --state-dir "$MEDIA_LOCAL_DEV_HOME"` with
the same private target and Docker context as `up`. The running sidecar must
include the warm-up handler. This command makes one authenticated, empty
loopback request inside the verified container. It sends no source or prompt,
performs no inference, and does not start or restart services. A busy engine
refuses the request. An already-loaded model is reused until the sidecar exits.
The command waits at most 600 seconds for the load. A timeout leaves the load
unconfirmed and it may still finish. Health remains available during loading.
Warm-up does not change the inference deadline or establish model qualification.

For the installed J-06 check, export `MEDIA_J06_OWNER_USERNAME` for the
authorized owner. With permission to ingest the prepared Tears of Steel clip,
`python3 stack.py prepare-j06-source` uploads the source and checks its license.
It does not grant performer consent. The source-use authority also requires an
owner-provided policy snapshot covering this exact version and principal for
`VISION` and `grounded-answer`. Configure the snapshot and digest as above.
After independent consent is recorded for the exact version, export `MEDIA_J06_SOURCE_ID` and `MEDIA_J06_SOURCE_VERSION`
from the registered artifact and run `python3 stack.py test j06-installed`.
This check restarts the pinned Media launcher and rejoins its vision sidecar
to verify durable replay. Schedule it when that interruption is acceptable.

### Installed Document Intelligence check on Big Buck Bunny

Enable the installed grounded-model profile as well as DI. The Media
grounded-answer route needs the local vision engine even for a silent clip.
For the local Linux AMD64 profile, pin the verified codec image ID as
`MEDIA_DEV_FRAME_WORKER_IMAGE` in the private target environment. Installed J-06
verification reuses a listening worker or starts and stops its own pinned worker.
To run the worker manually, use
`python3 stack.py frame-worker --image "$GHATANA_MEDIA_VISION_WORKER_IMAGE"`
on the selected host with JDK 27 and the SHA-256 image ID from the real
codec worker build. Keep it running during frame extraction. Only the
owner-only Unix socket directory is mounted read-only in Media. The host
accepts bounded MP4 bytes and a single frame ordinal from the same OS user,
invokes the existing isolated OCI extractor and returns a source-bound BMP
with the original PTS and timebase. Media verifies the response and performs
its existing crop, rights and provenance checks. The host accepts no caller
commands or paths. A missing worker fails closed. Production and broker-required
deployments cannot select this DEV transport.

### Installed J-05 tracking

The optional DEV DINO sidecar uses the pinned model at
`~/.local/share/ghatana-media/models/grounding-dino-tiny` and the Python 3.12
vision environment under the same root. Install the model with
`scripts/qualification/prepare-grounding-dino.py` before starting the target.
Set `MEDIA_DEV_GROUNDING_DINO_SIDECAR_ENABLED=true`,
`MEDIA_DEV_GROUNDING_DINO_SIDECAR_IMAGE` to the immutable local Linux AMD64
image ID, and `MEDIA_DEV_GROUNDING_DINO_TARGET_CLASS=dog` in the private target
environment. The sidecar is DEV-only and uses a per-target token and loopback
network namespace. It does not establish protected broker or production qualification.

With the target running and an existing vision-authorized local owner, run
`python3 deploy/local-dev/prepare_j05_source.py --state-dir <target> --owner-username <owner>`
to register the pinned licensed video. Then run
`python3 deploy/local-dev/verify_j05_installed.py --state-dir <target> --owner-username <owner>`.
The latter recreates Media and revokes the dedicated source license after readback.
Its journal prevents an accidental repeat after a partial or completed run.

If this target lacks a version licensed for grounding, select the owner with
`MEDIA_A6_OWNER_USERNAME` and run `python3 stack.py prepare-a6-source`.
This command resumes the same upload, checks the stored bytes and exact
license, and returns the artifact ID, immutable version ID and SHA-256.
Use those identifiers for the independent owner policy decision. Preparation
does not issue policy or change older J-19 grants.

For an independent A6 check, use the already registered J-19 degraded MP4
with catalog entry `blender-big-buck-bunny-j19-degraded-source` and the
current owner-issued VISION policy for its exact version and `grounded-answer`
purpose. Set `MEDIA_A6_OWNER_USERNAME`, `MEDIA_A6_SOURCE_ID`, and
`MEDIA_A6_SOURCE_VERSION` (the immutable version ID), then run
`python3 stack.py test vision-di-installed-bbb` with the matching FFmpeg
and Chromium installations. The selector uses the pinned installed launcher
and DI image. It does not upload a clip, modify grants, or restart services.

The selector sends `sceneTextOnly: true` to the DEV grounded-answer route.
It requires completed DI processing on three full-frame regions, checks
independently decoded BMP and PNG hashes, exact source version, ordinal,
PTS, model identity, returned text and box bounds, and rejects dropped rows.
This mode returns observations to the authenticated owner after renewed
rights checks. It never starts speech, vision captioning or answer generation.
Observations on the silent clip are model output, not a transcription
accuracy reference. A normal full-answer request with no usable DI evidence
still returns `422 GROUNDED_NO_EVIDENCE`.

### Installed J-23 offline scene edits

Set `MEDIA_J23_OWNER_USERNAME` to the selected project owner and point
`PLAYWRIGHT_BROWSERS_PATH` to the pinned Chromium cache. With loopback port
4178 free, run `python3 deploy/local-dev/stack.py test j23-installed` from the
Media checkout against the configured private target. Both the standalone and
combined selectors rebuild the client and declarations under the Gradle lock
before packing. The installed consumer checks the project head against the
current and exact revision reads. The selector creates
a dedicated empty project and leaves the committed revisions for readback.
It uses two PKCE sessions, offline reload, explicit replay and a competing edit.
The final edit deliberately loses its committed response and first receipt
lookup. After reload the browser must verify the original request against the
read-only receipt and current revision without resending the edit. The private
Compose launcher enables this with `MEDIA_DEV_TIMELINE_EDIT_RECEIPT_ENABLED`.
An older installation returning 404 on receipt lookup must keep the draft
unresolved until the updated launcher configuration is running.
It never attaches a source file. A device authority must separately qualify
browser key custody. The disposable `j23-faults` selector covers the destructive
fault cases without changing the installed project. The combined `J-23` selector
requires the selected owner and runs both methods.

### Installed J-23 source clip edits

Use `j23-clip-installed` only after the project owner selects a dedicated
project, its exact current head, an empty video track and an authorized video
source. Set `MEDIA_J23_OWNER_USERNAME` as for the scene selector. Supply
`MEDIA_J23_CLIP_PROJECT_ID`, `MEDIA_J23_CLIP_HEAD_REVISION`,
`MEDIA_J23_CLIP_TIMELINE_ID`, `MEDIA_J23_CLIP_TRACK_ID`,
`MEDIA_J23_CLIP_SOURCE_ID`, `MEDIA_J23_CLIP_SOURCE_VERSION`,
`MEDIA_J23_CLIP_SOURCE_SHA256`, `MEDIA_J23_CLIP_SOURCE_OUT_TICKS` and
`MEDIA_J23_CLIP_RATE`. The last two define the owner-selected source range
from zero and its integer ticks per second. The source must be at most 50 MiB.

Run `python3 deploy/local-dev/stack.py test j23-clip-installed` with the
same private target and browser setup as the scene selector. The driver
verifies the exact source metadata and byte digest, then creates three clip
revisions and a competing scene revision on the selected project. It checks
encrypted offline reload, explicit conflict resolution and original receipt
readback after a lost reply. The host must admit current source use on every
write. Metadata and owner selection grant no rights. A changed head or source
refuses the run. The driver leaves committed revisions in place.

### Isolated J-26 owner erasure

With the selected private target running and Playwright Chromium available,
run the following from the Media checkout. The Docker context must have the
installed Media image, `postgres:16-alpine` and `localstack/localstack:3.8`.

```sh
python3 deploy/local-dev/stack.py --state-dir "$MEDIA_LOCAL_DEV_HOME" verify-j26-owner --owner-username "$MEDIA_J26_OWNER_USERNAME"
```

The command checks the installed target and uses the selected owner's PKCE
login. It starts a separate Media process with the verified read-only launcher,
fresh PostgreSQL and a versioned LocalStack bucket. It generates one noise WAV,
checks a temporary test hold and its release, erases that file and verifies the
receipt after restart. There is no existing artifact or API target argument.
For a provider regression run before reinstallation, `--provider-sha256` pins
the exact locally built aws-postgresql JAR to mount read-only in that process.
The installed distribution stays unchanged.

The restore check attempts to reinsert the original row while the journal is
intact. It also restores two full database dumps into quarantined databases on
temporary storage. Against the independent live journal, the pre-erasure dump
must fail and the post-erasure dump must preserve the tombstone without the
artifact. Neither database is served. This check depends on a surviving journal.
It cannot recover a lost journal or recall copies exported to other systems.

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

`MEDIA_DELIVERY_DEV_ENABLED` defaults to `false`. Receiver configuration remains inert when delivery is disabled or no URL is present. If delivery and a URL are configured, `stack.py up` fails closed for malformed loopback URLs, incomplete identity/tenant bindings, missing referenced secrets, or out-of-range timeouts. In the DEV profile, delivery accepts either the explicitly enabled DEV identity or required and fully configured OIDC with the DEV identity disabled. Keep the managed PKCE target on required OIDC. Transfer rights are resolved against the exact artifact version and digest with purpose `media.dev.delivery.export:dev-http-receiver` for this receiver and `media.dev.delivery.export:dev-local-directory` for the local directory. A configured destination alone establishes no receiver authorization, destination ACK, recipient readback or J-22 acceptance. The configured receiver values and an actual receiver ACK are still required before J-22 can close.

The protected J-16 mux uses a separate, self-contained FFmpeg pair. On Linux, build a local image with `scripts/build-protected-recorder-image.sh <base-image-sha256> media-dev-recorder-tools:<tag> <absolute-work-directory>`. The script verifies the official FFmpeg release signature and SHA-256, builds the minimal LGPL toolchain, and prints the resulting image ID and executable digests. It requires a C compiler with static libc, GnuPG, curl and Docker. The source archive and build identity are included in the image. Use the image and exact digests through the existing deployment configuration. The focused `protectedDeploymentToolsMuxThePinnedJ16Source` test reads `MEDIA_DEV_RECORDER_FFMPEG`, `MEDIA_DEV_RECORDER_FFPROBE` and their corresponding `_SHA256` variables. This build covers the J-16 copy, lossless audio and caption path. Other recorder profiles need their own measured capabilities.

The complete J-16 project render also needs H.264 encoding, zscale and exact frame extraction. For the local DEV qualification image use `scripts/qualification/prepare-j16-static-recorder.sh FFMPEG_TAR X264_TAR ZIMG_DEB BASE_IMAGE_ID media-j16-recorder:<tag>`. This build links GPL x264 and includes the corresponding license notices. It requires Linux x86-64, GCC/G++, static libc and zlib, pkg-config, dpkg-deb and Docker. `J16_BUILD_JOBS` may be set to an integer from 1 through 8 and defaults to 1. The script checks the pinned SHA-256 of each input and the host zlib archive before building, then checks the compiled capabilities and static ELF layout.

The pinned inputs are FFmpeg 8.1.3 from `https://ffmpeg.org/releases/ffmpeg-8.1.3.tar.xz`, Ubuntu's `x264_0.165.3222+gitb35605ac.orig.tar.gz`, and `libzimg-dev_3.0.6+ds1-1_amd64.deb`. The latter two are under `https://archive.ubuntu.com/ubuntu/pool/universe/x/x264/` and `https://archive.ubuntu.com/ubuntu/pool/universe/z/zimg/`. The qualification script checks the FFmpeg release SHA-256. To verify its detached signature, use `ffmpeg-8.1.3.tar.xz.asc` from the release directory and `https://ffmpeg.org/ffmpeg-devel.asc`, checking the `VALIDSIG` fingerprint `FCF986EA15E6E293A5644F10B4322F04D67658D8` as the minimal protected build does. Retain corresponding sources and licenses when distributing GPL binaries.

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

For `stack.py test J-03`, the selected private target must contain the verified
Whisper Tiny bundle. The isolated tests use their own issuer, membership,
source license registrar and storage. They verify the pinned audio against
the product license catalog without changing the installed speech provider.
The automated OIDC reviewer exercises the revision checks. Human approval
and production speech qualification remain separate requirements.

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

### PXD-291 profile decisions and recovery

Use the isolated Media database with V079 in public. A protected database administrator
must provision NOLOGIN groups named `media_pxd291_qualification`,
`media_pxd291_destination` and `media_pxd291_profile` to the respective authorized
individual logins. Use authenticated, individually attributable connections with
certificate verification. Keep the schema owner separate from those logins and the
launcher. Do not give the launcher or decision logins direct write access to either
V079 table. Check existing ownership and inherited privileges before installing.
Run `psql -X -v ON_ERROR_STOP=1 -f deploy/local-dev/transcode-authority.sql` once
on that connection as the protected administrator. The installer creates no logins
or decisions. Run `test-transcode-authority.sql` only in an empty disposable test database.

A verified nonhuman license must explicitly include `media.deliver.transcode`
for the exact source version, local FFmpeg provider and transient retention.
A generic delivery purpose does not qualify. The registrar refuses to mix
different retention policies in a single grant. Keep existing source registrations
unchanged when their scope is different.

The only supported target is WAV to mono FLAC at 8000 Hz,
`media.dev.transcode.flac-8khz-mono` version 1 with
`delivery-destination:media.dev.private-artifact-registration:1`. Each signer must
independently check the three source decision references, the exact installed
local-ffmpeg-transcode-v1 configuration including codec binaries and image, the target
schema digest, the limits and the earliest expiry of those decisions. Prepare the
same typed value on each authenticated connection using bound parameters in this order.

```sql
PREPARE record_decision AS
SELECT media_pxd291.decide($1, ROW(
  $2, $3, $4, $5,           -- decision, profile approval, qualification, destination approval
  $6, $7, $8,               -- provider profile ref, provider version, profile version ref
  $9, $10, $11,             -- configuration SHA-256, target schema SHA-256, absolute expiry
  $12, $13, $14, $15, $16   -- input bytes, output bytes, attempts (1), cost units, duration ms
)::media_pxd291.proposal);
```

Use `qualification` and `destination` for the first two decisions in either order.
The profile owner checks both rows in `media_pxd291.endorsement` and explicitly
executes the same statement with `profile`. Use short read-committed transactions.
On a lost acknowledgement, inspect the exact decision before retrying. Bind
`decision_ref` as a psql variable to the original immutable identifier.

```sql
SELECT * FROM media_pxd291.endorsement WHERE decision_ref = :'decision_ref';
SELECT a.*, e.event_ref, e.occurred_at FROM public.media_transcode_profile_approvals a
LEFT JOIN public.media_transcode_profile_approval_events e USING (decision_ref)
WHERE a.decision_ref = :'decision_ref';
```

Any of the three authorities can call
`SELECT media_pxd291.withdraw(:'decision_ref', :'event_ref', :'reason')` to cancel
a pending proposal or revoke an applied decision. Use a fresh decision ID after withdrawal.
For the approved target set `MEDIA_DEV_TRANSCODE_ENABLED=true` in the private target
environment. Set `MEDIA_DEV_TRANSCODE_IMAGE_ID` to the qualified local image ID and
`MEDIA_DEV_TRANSCODE_FFMPEG_DIGEST`, `MEDIA_DEV_TRANSCODE_FFPROBE_DIGEST`,
`MEDIA_DEV_TRANSCODE_CONFIGURATION_DIGEST` and `MEDIA_DEV_TRANSCODE_SCHEMA_DIGEST`
to the independently verified `sha256:` values. Managed `up` disables image building
and pulling for this service. The launcher checks the executables and both decision
digests again before dispatch. The private transcode-spool directory retains receipts
across launcher replacement. Include it in the target's copy and erasure checks.

Reconciliation additionally requires a separate authenticated principal and current
Shared policy for the exact tenant and job. Bind operation
`media.operation-slice.reconcile-job-outcome`, permission `media:job:reconcile`,
purpose `recovered-output package-finalization purpose`, target type `MEDIA_JOB`
and equal jobId and policyTargetId. Use the protected owner policy snapshot mount.
Profile approval neither grants source rights nor authorizes reconciliation.

### Installed launcher monitoring

With the recovered Docker context and state directory selected, run
`python3 deploy/local-dev/stack.py monitor up`. The command verifies the daemon,
database and Compose target before attaching the pinned Prometheus scraper to
the existing launcher network. It starts a separate monitoring project with
loopback-only API ports. Use `monitor status` to rediscover the URLs after a
restart and `monitor down` to stop monitoring without deleting retained data.
Prometheus keeps up to 48 hours or 256 MB of local series. The scrape includes
the stage histograms for transcode admission and, when instrumented, source
authorization. A stage count of zero gives no latency evidence. Alertmanager
exposes local alert state by default.

Only with operator authorization, provision a private `paging` directory (0700)
in the selected state directory. Its non-root owner supplies `url` (HTTPS
webhook without credentials, query or fragment) and `token` (revocable bearer
credential) as separate 0600 regular files. Use `monitor up-paging` to enable
delivery or rebind rotated files. This can send real notifications immediately.
Only critical media-local launcher scrape failures and their resolutions route
to this receiver. Redirects are disabled. The Alertmanager API becomes internal
and its notification state persists separately in `paging/data`. Verify receipt
with the operator. Use `monitor down` then `monitor up` to return to local mode
before any outage drill.

Run `python3 deploy/local-dev/test-monitoring.py --state-dir "$MEDIA_LOCAL_DEV_HOME"`
to check the actual scrape, alert delivery and recovery. This deliberately
disconnects the scraper from the launcher network, restores it and restarts the
two monitoring containers. The launcher and its database remain in service.
This check does not measure provider quality or qualify load budgets.

For a private machine-controlled receipt drill, run
`DOCKER_CONTEXT=default python3 deploy/local-dev/test-private-alerts.py --state-dir "$MEDIA_LOCAL_DEV_HOME"`
against the bound Media target. It creates a separate monitoring project, disconnects
only its own scraper, verifies matching firing and resolved receipts, restarts the
receiver, and removes the temporary containers and volumes. Receipt records remain
in the target's private `private-alert-receipts` directory. No external paging is used.

The bounded control-plane diagnostic in `scripts/qualification/profile-control-plane.mjs`
accepts a private JSON configuration containing `tenantId`, `principalId`,
`statusJobId`, `requestTemplate`, `tokenFile` and `journalFile`. The template must
be an authorized canonical transcode request for the selected immutable source and
current profile. Use `--check` to validate the input and `--execute-diagnostic`
to send up to 54 real admissions to the loopback target. The journal records request
identities before dispatch and preserves uncertain outcomes for reconciliation.
This diagnostic does not establish PXD-296 qualification. The full schedule requires
verified hard-limit tiers, controlled durable in-flight jobs and exclusion of provider
execution.

For the isolated, pinned transcode target, inspect the full control-plane schedule with
`python3 deploy/local-dev/profile_control_plane.py --state-dir "$MEDIA_LOCAL_DEV_HOME" --check`.
Use `--preflight` with the same state directory to inspect the live target binding,
installed hold, telemetry, owner policy, source binding and current profile approval
without changing roles, containers or jobs. It exits nonzero when a required
preliminary check fails. The source-rights allowlist check concerns provisioning
and is informational when rights already exist. Preflight does not verify current
source admission or establish qualification.
Before provisioning a fresh target, run
`python3 deploy/local-dev/profile_control_plane.py --check-host --images "$MEDIA_IMAGE_ID" "$AUTH_IMAGE_ID"`.
This read-only check requires the fixed profile's CPU and memory floor and both exact
local image IDs. It does not establish spare capacity or qualification.
The explicit `--execute-full` mode recreates only the bound Media service at each
reference tier. It requires an idle target, the installed qualification-hold code,
an exact licensed transcode source and sufficient private journal space. Install
the owner policy on the bound target before execution. The driver checks its
read-only mount and digest before temporary cancellation access, on each
tier and after restoration. It requires one current profile approval for
the exact configuration, schema, limits and private destination before a
restart and again on each recreated service. Overlapping approvals fail this
check. Missing PostgreSQL pool histograms stop the run before any temporary
role change. Each tier still needs fresh, process-bound telemetry, and the
launcher checks authority on every submission.

The capacity replica uses the ordinary launcher's JVM defaults.
The private HTTPS proxy reuses connections to Shared without caching decisions
or retrying requests. Every delegation and membership check still reaches Shared.

For an expired, previously approved local profile, the existing
`python3 deploy/local-dev/transcode_target.py --state "$MEDIA_LOCAL_DEV_HOME" --shared ../ghatana-shared renew-decision`
workflow requires the bound DEV authorities and an idle deployment. It verifies
the installed codec and a fresh private artifact before recording a new decision.
Expiry, withdrawal, changed inputs and missing approvals remain distinct. A source
license alone does not approve a profile. Preserve the prior journal and inspect
any uncertainty before dispatching work.

The driver rebinds enabled private receivers and model services to the replaced
Media container, then rechecks source rights on the recreated service. It offers
50 requests per second per surface, with 30 warmups and 1,000 measured arrivals
per repetition, three repetitions per tier. The upper bound is 9,351 durable
submissions and corresponding cancellations. This creates durable job history.
An incomplete warmup stops further submissions and leaves the profile unqualified.
The runner records the incomplete window, drains known jobs and retains any
uncertain outcomes for reconciliation. Missing or invalid latency samples fail
the window. Every passing profile still needs all nine complete repetitions.
The provider holds exact-source attempts before any
FFmpeg effect. The driver verifies terminal cancellations and restores the normal
target only when no work remains uncertain. An uncertain submission or cancellation
is recorded in the private journal and is never automatically resubmitted. Inspect
the original identities before restoring or retrying. The result covers the local
control plane only. Provider quality and production qualification remain separate.
Use `--inspect-journal` with the same state directory to list uncertain requests
and unresolved job identities without issuing any mutations. Preserve the private
journal and reconcile those original identities before starting another run.
The driver reserves space in 1 MiB blocks and durably syncs each event in
its own 8 KiB slot before proceeding. On normal close it trims unused space.
After an interruption, use the inspector to read both legacy JSON lines and
the new padded records. It accepts only complete unused slots at the end.
An interior gap, torn record or failed write requires inspection.
When all jobs were held and cancelled, the next run verifies both restorations,
the original request digests, provider receipts, terminal cancellations and
absence of outputs against the journal and database. It retains the original
journal and result under their run identifier. A drained warmup can still fail
the capacity criteria.

If provisioning fails before the first submission, the next run can preserve
the empty journal and failed result under an `unstarted-` identifier. This
requires a matching policy, zero submissions, no pending identities, verified
restoration of both the target and roles, and a database check for conflicting
work. An empty journal alone gives no permission to start another run.

For each window, `clientShedByStage` attributes missed admissions to the
occupied lane. `afterResponse` separates the acknowledgement and journal from
verification of the real hold. The cleanup stages separate the cancellation POST
from any additional terminal readback and journal flush. These intervals are
diagnostics only. Source-policy and evidence timings are per-process deltas over
the tier, including seeding and drain. The endpoint percentiles, complete arrival
counts and durable cancellation requirements are unchanged.

### Optional private capture peer

Remote capture is disabled by default. For an authorized peer, configure only
the selected target’s owner-only `.env` (0600). The local stack ignores inherited
`MEDIA_CAPTURE_GRPC_` shell variables. Leave all settings with that prefix
absent to disable capture.

- Set `MEDIA_CAPTURE_GRPC_HOST` to a DNS name or IP address matching the peer
  certificate and `MEDIA_CAPTURE_GRPC_PORT` to 1–65535. The optional
  `MEDIA_CAPTURE_GRPC_TIMEOUT_MS` accepts 1–30000 and defaults to 5000.
  `MEDIA_CAPTURE_GRPC_BATCH_FRAMES` optionally limits audio frames per pull to
  1–128 and defaults to 128. Lower values reduce per-pull source authorization
  work and require more pulls to consume the same source.
- Supply all three exact binding values `SOURCE_REF`, `SOURCE_VERSION` and
  `CLOCK_EPOCH` with the prefix `MEDIA_CAPTURE_GRPC_AUDIO_`,
  `MEDIA_CAPTURE_GRPC_VIDEO_` or `MEDIA_CAPTURE_GRPC_MULTIMODAL_`. Omit all keys
  for an unused modality. Mixed capture requires a sealed AV container with a
  complete native packet index, a shared clock and current source grants for
  multimodal, audio and video operations.
  Use literal values without quoting or shell substitution. Pins accept ASCII
  letters, digits and `._~:/@%+,-`.
- Each selected modality may also set `SEQUENCE_START` to its indexed source's
  exact initial Media sequence. It defaults to 0 and must be a canonical decimal
  from 0 through 2147483646. The source index must leave room for every frame
  and the terminal offer. A changed start cannot resume an existing session.

Provision the peer trust roots, client certificate chain and private client key
as `media-capture-grpc-trust-roots.pem`, `media-capture-grpc-client-cert.pem`
and `media-capture-grpc-client-key.pem` in the target’s private `secrets/`
directory (0700). Use owner-held regular files without symlinks, group or
other write access. The key must have mode 0400 or 0600. Do not set credential
paths in `.env`. On the next managed `up`, the stack mounts only those three
peer files read-only under `/run/secrets/` and passes their paths to the
launcher. It rejects incomplete configurations before starting services.

After opening and connecting a canonical session, the host calls
`MediaRuntime.captureAudioSource` or `captureVideoSource` with tenant,
principal, session ID and connection token for one bounded batch. The peer
must independently authorize the workload, source, workspace and consent.
The client performs no automatic reads on connect.

### Optional private capture source

The deployment may enable the existing read-only capture service with
`MEDIA_CAPTURE_SOURCE_PORT` and `MEDIA_CAPTURE_SOURCE_INDEX_SHA256` in the
target's private `.env`. Place the pinned `index.json` in the target's
`capture-source/` directory and the deployment-provisioned
`media-capture-source-{trust-roots,server-cert,server-key}.pem` files in
`secrets/`. Both directories must be private to the target owner. The stack
mounts these files read-only and exposes no host port.

The index uses `media.capture.source-index.v1` with a `sources` array. Each
entry binds `peerSha256`, `tenant`, `principal`, `workspace`, `session`,
`purpose`, `source`, `version`, `clockEpoch`, `kind`, `sequenceStart`,
`firstCursor`, `file`, `fileSha256`, `sealed` and `frames`. File paths
are absolute container paths under the mounted directory. Each frame has
`offset`, `length`, `sha256` and `transportMillis`. Video frames also have
a `video` object with `ticks`, `numerator`, `denominator` and `keyFrame`.
The source file digest must match the exact registered artifact version.
The peer pin and index provide routing and integrity only. Each read also
requires the current canonical session, workspace, source-processing rights
and a configured, current consent authority. Missing authority fails closed.
The installed path admits sealed DEV_ONLY stereo 48 kHz PCM WAVs and MP4 video
when their native clocks can be verified. PCM ranges must cover the source in
order with transport milliseconds matching the sample clock. Video requires the
configured FFprobe and exact decoded presentation timestamps and packet ranges.
The source-rights record must identify the session owner and workspace, bind
the same clock evidence, and authorize `stream:AUDIO` or `stream:VIDEO` for the
selected purpose in `local` with no provider retention. Procedural masters use
the verified master report. Other recordings must carry the native clock
evidence digest and a current source-holder grant matching the live session's
consent ID. Nonhuman sources use `ORIGINAL_NONHUMAN` and
`NOT_APPLICABLE_HUMAN_CONSENT` only when verified.
Provision certificates and source rights through the existing deployment and
rights authorities before enabling the service.

For a sealed 48 kHz stereo PCM WAV, this command stages a new v3 index and
an exact copy of the source in a private directory. Supply only a locally
authorized copy of the registered WAV and the public client certificate.

```sh
node scripts/media-dev-capture-index.mjs descriptor.json registered.wav client-public-cert.pem new-staging-directory
```

The descriptor contains `tenant`, `principal`, `workspace`, `purpose`, `source`,
`version` and `fileSha256` from the exact registered source and authorized owner
context. Optional `sequenceStart` and `firstCursor` default to zero and must
match the canonical session. The command prints the index and certificate
digests. It refuses to replace an existing directory. Install the staged files
under the target's private `capture-source/` directory using the deployment's
existing ownership and permission controls, then pin the index digest in the
target configuration. The index grants no source rights or consent. The live
service checks the exact source, current rights and canonical session on each
read. Provision TLS trust and server credentials separately through the
deployment authority.

For sources registered before a stream exists, use
`media.capture.source-index.v3`. It has the same fields as v2 except that
`session` must be omitted. The service binds the requested session through its
canonical owner, checking the pinned tenant, principal, workspace, purpose,
source version, kind, initial sequence and clock on every read. The peer
certificate and current source rights and consent remain mandatory. V1 and V2
continue to require the exact session ID. Mixed sources may use the existing
DEV source-rights command with `--authorization-bundle multimodal-capture-v1`
and an explicit `--purpose`, `--region local` and
`--provider-retention NONE`. This registers the three exact stream operation
and purpose pairs for the authenticated source owner. It cannot establish
consent or grant a source owner identity.

For a sealed MP4, the same staging command accepts a descriptor with
`kind` set to `VIDEO` and `clockEpoch` set to the exact registered
artifact's `sourceClockId`. Supply the absolute resolved FFprobe executable
as the fifth argument.

```sh
node scripts/media-dev-capture-index.mjs descriptor.json registered.mp4 client-public-cert.pem new-staging-directory /usr/bin/ffprobe
```

The tool probes a private snapshot of the pinned bytes and records each
decoded frame's native presentation time, packet range, key-frame flag and
digest. The serving runtime independently verifies the complete native clock
and current source rights. Nonzero-origin, unordered or unverifiable video
is refused. The staged index does not grant rights or establish consent.

### Owner-authorized generated video capture

For an isolated, running DEV target, the following creates a new synthetic
test-pattern video and uploads it through the target owner's PKCE session.
Use canonical absolute executable and file paths. Set the same Docker context
and `MEDIA_LOCAL_DEV_PORT_OFFSET` used when initializing the target. The new
generation directory must not exist.

```sh
node deploy/local-dev/capture-video-source.mjs generate \
  /absolute/private/new-video-dir /usr/bin/ffmpeg /usr/bin/ffprobe
python3 deploy/local-dev/capture-video-target.py \
  --state-dir /absolute/private/target --owner-username media-owner \
  upload /absolute/private/new-video-dir/generated.mp4 \
  --ffmpeg /usr/bin/ffmpeg --ffprobe /usr/bin/ffprobe
```

The upload reproduces the generated bytes and returns the exact artifact ID,
version, digest and measured clock metadata. It creates no rights or consent.
The actual owner must separately establish `MEDIA_RIGHTS` for `PROCESSING`
on that version through the existing authenticated rights workflow. The
privileged source owner must also use `media-dev-source-rights plan` and
`apply` with the exact artifact/version, `--source-kind ORIGINAL_NONHUMAN`,
`--human-consent-disposition NOT_APPLICABLE_HUMAN_CONSENT`, an empty
`--consent-decision-id`, the returned `sourceClockEvidenceRef`, actual
source provenance, `--operation stream:video`, `--purpose vision.track`,
`--region local`, `--provider-retention NONE`, a current expiry and a unique
correlation ID. This is appropriate only for genuinely original nonhuman
material. The command requires the verified source-owner role and an
externally provisioned root-managed allowlist for this exact target. Keep the
OIDC token on standard input as required by the existing command. An absent
allowlist or an owner without the required authority blocks provisioning.

After both authorizations are current, provision capture TLS through the
deployment's existing authority, then stage the exact registered version.
For an isolated local DEV target, the following issues a dedicated, 90-day
transport CA and separate server and client certificates. The CA signing key
is discarded after issuance. This grants no source rights or session consent.

```sh
python3 deploy/local-dev/capture-video-target.py \
  --state-dir /absolute/private/target --owner-username media-owner provision-tls
```

The provisioner checks the bound live target and refuses existing capture
configuration or TLS files. The source service remains stopped until the
target is explicitly restarted.

The read-only `preflight` command accepts the same arguments as `install`.
It checks the live target binding, local owner binding, measured video, exact
source rights, TLS and unused configuration. It exits nonzero when a local
prerequisite fails. Authenticated processing rights and live session consent
remain unchecked until their respective authorized workflows run.

```sh
python3 deploy/local-dev/capture-video-target.py \
  --state-dir /absolute/private/target --owner-username media-owner \
  install ARTIFACT_ID VERSION vision.track \
  /absolute/private/new-video-dir/generated.mp4 --ffprobe /usr/bin/ffprobe \
  --port 19451 --loopback-client
```

`install` checks the current owner, registered bytes and existing rights,
stages a new private index and pins its digest in the target configuration.
It refuses an existing capture configuration and does not restart services.
`--loopback-client` additionally configures the existing Media capture client.
Restart the selected target through `stack.py up` when ready. Live capture
still requires a separately authorized canonical session and current consent
authority. Staging alone establishes neither a live session nor qualification.

### Bound DEV capture recovery

The J-29 recovery runner requires an already installed, sealed VIDEO index
authorized for the `capture` purpose, a dedicated current capture consent for
the target principal, and `MEDIA_CAPTURE_GRPC_BATCH_VIDEO_FRAMES=1` in the
bound target configuration. The source rights and consent must be established
through their respective authorized workflows. This runner recreates only the
bound Media service and revokes the supplied dedicated consent.

For this journey, use the exact `stream:video=capture` grant and `capture`
installation purpose. The `vision.track` example above authorizes no capture
session. With `--loopback-client`, the installer pins one video frame per pull
for `capture` and rechecks the artifact workspace, expiry, source clock and
operation-purpose binding after packet indexing. Recovery checks that the client
targets the staged listener at `127.0.0.1` on the same port before each sign-in.

Use an expiring, local-only capture grant with external and biometric processing
disabled. The runner verifies the owner, both listeners, index digest, source
version and clock on both sides of the restart. The policy must permit reading
this grant and revoking its original version. The revocation request ID is
`j29-revoke-` followed by the lowercase SHA-256 of the UTF-8 string
`<consentId>:<decimalVersion>`. The runner persists that ID before dispatch
and checks the consent readback and denial of terminal receipt access.

```sh
python3 deploy/local-dev/capture-session-recovery.py \
  --state-dir /absolute/private/target --owner-username media-owner \
  --consent-id DEDICATED_CONSENT_ID \
  --recreate-bound-media --revoke-dedicated-consent
```

The private checkpoint contains the stream token. Preserve it if an operation
is interrupted and inspect the outcome before any further action. The runner
refuses to replay an ambiguous mutation or overwrite an existing checkpoint.
The deployed recovery path requires a live authorized target to verify.

### Private signed-ACK receiver

For an isolated, bound local target, provision and start the private receiver
with `private_ack_target.py --state-dir <target> provision` and
`private_ack_target.py --state-dir <target> start`. The commands require the
target's existing local Docker context and Shared checkout. They preserve an
existing receiver configuration and keep the two generated credentials in
owner-only target files. The receiver stores bounded, write-once objects in its
own private SQLite directory and signs its readback using a separate key.

Run `private_ack_target.py --state-dir <target> verify` to check the deployed
receiver's signed partial and final receipts, replay, and credential denial.
This verifies receiver transport only. A Media export still requires the
current exact-version review and external-delivery rights enforced by Media.

### Local transcode policy

After the deployment-owned transcode workload registers a cataloged CC0 source,
`transcode_policy.py --state-dir <target> <artifact> <version>` provisions one
exact source, principal, workspace, purpose and local provider rule. It reads
the current source and license records from the bound database, retains the
existing Shared policy rules, and writes a new private snapshot. The original
snapshot is preserved. Activate it through the managed Media restart. Processing
workers have no access to this provisioning path or policy files.

For the generated J-06 source, `grounded_policy.py --state-dir <target>
--owner-username <owner> <artifact> <version>` similarly verifies the current
licensed source and its workspace before adding the exact local PaddleOCR rule.
It preserves existing rules and requires a managed Media restart to take effect.

For compatible source-free journey checks, `stack.py test-batch J-21 J-22`
validates the existing selector manifest and runs the union of selected tests
under one Gradle lock. It rejects installed and model-dependent journeys, and
fails if selected JUnit cases are missing or skipped. Run installed journeys
individually with their required target configuration. A passing selector only
establishes the behavior exercised by its tests.

For the managed J-23 clip check, run `prepare_j23_clip.py --state-dir <target>
--owner-username <local-owner>` to prepare a dedicated project from the pinned
licensed J-18 clip. Set `MEDIA_J23_OWNER_USERNAME` to that owner and
`MEDIA_J23_MANAGED_POLICY=1`, then run `stack.py test j23-clip-installed` with
the same target. The check refreshes the exact project-head policy and recreates
only the isolated Media service as needed. Run it while no other installed
journey is using the launcher. Existing explicitly selected clip inputs remain
supported without the managed flag.

### J-13 generated rig inputs

The geometry pack has no provisioned license or owner rights. With a current
authorized DEV owner session, set `GHATANA_MEDIA_BASE_URL` to the loopback Media
origin and `GHATANA_MEDIA_BEARER_TOKEN` to the session token. Build the SDK in
`libs/audio-video-client/dist` before staging.

```sh
node scripts/media-dev-j13-stage.mjs stage <unique-run-id> <new-state.json>
```

This uploads the pinned texture, then creates and uploads the spec containing the
server-issued opaque texture identity. It records dispatch intent and returns
the exact version IDs and digests. It grants no rights. An interrupted stage
requires reconciliation of the saved intent before further effects.

The actual owner must establish `MEDIA_RIGHTS` / `PROCESSING` for each exact
version through the verified Explorer rights workflow. The privileged source
owner must also provision each version for
`media.operation-slice.attach-source-asset` / `media.project.source-asset.attach`
using the existing `media-dev-source-rights` command. That command requires a
verified owner with `media:source-rights:dev:provision`, the root-managed
exact-target allowlist, actual provenance and clock evidence, and a current
expiry. It accepts the OIDC token on standard input. The owner determines the
source kind and consent disposition from the actual source. Shared source and
project policy must independently permit attachment.

```sh
node scripts/media-dev-j13-stage.mjs bind <state.json>
```

Binding checks current rights and exact backend bytes before creating a
dedicated project and committing both versions to its timeline. The server
rechecks source-use and workspace authority at attachment. The resulting
`input` in the state file can be passed to the J-13 rig client. Its render
command requires a new durable state file and supports read-only reopening.
The staging script creates no catalog license, human statement or source-rights
record.
