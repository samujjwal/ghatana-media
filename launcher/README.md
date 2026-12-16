# Media launcher distribution

Build the launcher distribution with:

```bash
./gradlew :services:media:launcher:installDist
```

The installation at `launcher/build/install/launcher` contains two entrypoints:

- `bin/launcher` starts the Media Runtime HTTP service.
- `bin/vision-service` starts the standalone Vision gRPC server using the same packaged runtime classpath. This includes the launcher's `ComposedMediaRuntimePortFactory` ServiceLoader registration, without making Vision depend on the launcher.

For a persistent host, configure an owner-provisioned Media policy snapshot and
include exactly one durable `com.ghatana.governance.PolicyAuditSink` provider on
the launcher classpath. Set `MEDIA_POLICY_SNAPSHOT_PATH` to an absolute regular
file and `MEDIA_POLICY_SNAPSHOT_SHA256` to its lowercase SHA-256. The JSON uses
`schemaVersion: "media.policy-snapshot.v1"` with a source, exact version, and
versioned rules. The launcher validates the immutable snapshot, constructs one
Shared `PolicyEngineImpl`, and injects that same engine and version into the
source-rights and native-lifecycle adapters. ALLOW rules must bind a non-wildcard
tenant, authenticated principal, selected workspace, operation, target type and
exact target; source-use rules also bind the immutable source version and digest,
purpose, processing region, provider retention, and consent reference or
disposition. The runtime never supplies fallback ALLOW rules. Missing, duplicate,
or invalid snapshot/audit inputs leave the authority unavailable and persistent
runtime readiness fails closed.

With the normal `MEDIA_*` configuration set, start the installed runtime on Linux with:

```bash
java -cp "$MEDIA_INSTALL/lib/*" com.ghatana.media.launcher.MediaLauncher
```

This uses the installed application and provider libraries. The generated
`bin/launcher` script uses the same packaged classpath.

Set `VISION_CAPABILITY_PROFILE=OCR_ONLY` and the required `DI_*` endpoint/provider/model configuration to select the Document Intelligence consumer path. The launcher runtime must also be configured and admitted through the normal `MEDIA_*` environment settings. Missing factory/runtime/rights or DI admission remains fail-closed. This entrypoint does not itself qualify a DI worker, OCR quality, or source rights.

The runtime-backed scene-text source can dispatch to the pinned local DI worker only with current source authority for the exact version, purpose, provider, region and retention policy. A still image uses frame zero. For video, the bounded extractor checks the exact frame ordinal and presentation time before cropping. Human sources also require applicable current consent. External DI dispatch remains disabled because the source probe cannot revalidate external-processing consent.

The Vision module's own `installDist` remains a development-only distribution and does not contain the launcher factory. Use the launcher distribution when starting Vision as a standalone process that requires the canonical Media runtime port.

Production plan fingerprints from the Java H-02 compiler now include tenant,
project, and origin identity and use length-framed inputs. Earlier fingerprints
will change. Existing plan or run records must be reconciled against their
original inputs before further effects; a newly compiled fingerprint does not
rewrite an existing run or authorize replay. The compiler produces a plan,
not a rights decision or provider admission.

The H-02 DAG places its manual rights-review gate before capture. The H-07
step coordinator does not yet enforce DAG dependencies or convert a skipped
manual gate into approval: callers must not dispatch child steps from a skipped
or unresolved gate. Source-specific rights and consent are separately checked
at each effect boundary. A durable, dependency-aware production executor is
still required before this plan can establish a real capture outcome.

## Private capture provider

A host with an authorized source can start `CaptureGrpcProvider.start` with a
dedicated port, client trust roots, server certificate chain and private key,
the canonical `MediaRuntime` and an owner-supplied `Authority`. The host owns
the returned gRPC server and must shut it down. The launcher opens no capture
listener by default.

The resolver must match the verified peer certificate to an admitted workload
and check current rights, consent, device version, workspace, purpose and clock
before returning an independently resolved `Source`. The request supplies
selectors only. The index contains exact byte ranges, SHA-256 digests and
transport times, plus native rational PTS and keyframe flags for video. Keep
the same first cursor and immutable prefix while a source grows. Mark it
sealed only once the indexed data is complete. Replacing a source requires a
new authorized binding.

`CaptureGrpcClient.connect` requires client credentials and the provider trust
roots. Pass the connected session to `captureAudio` or `captureVideo`. After
backpressure or a lost response, resume from the canonical session. Reading
the file or completing the RPC never acknowledges data. The existing session
store commits the source cursor and Media sequence together after the
streaming provider acknowledges and the source and consent checks pass.

For an authenticated HTTP caller, use `POST /api/v1/streams/capture` with
the ordinary stream-open JSON for AUDIO or VIDEO. The launcher chooses the
configured peer, source revision and clock. A supplied clock must match.
After connecting, send an empty `POST /api/v1/streams/{sessionId}/capture/0`
with the stream token and the same actor and workspace. The response reports
the disposition, acknowledged frame count and last source cursor as decimal
text. A zero count has cursor `"-1"`. Never interpret HTTP 200 as an ACK.

Use the session's last committed Media sequence plus one for the next batch.
After a lost response or conflict, read the session again before continuing.
Do not advance on an unknown outcome or resend a batch automatically.
A changed source version requires a new session, including before the first
ACK. Neither route accepts caller-selected file paths, keys or peer endpoints.
