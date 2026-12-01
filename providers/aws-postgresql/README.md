# Media AWS and PostgreSQL Providers

## Vision, consumers, and non-goals

This provider package supplies durable PostgreSQL runtime state and S3 object
storage for Media. The transactional lifecycle outbox is one provider-owned
persistence boundary consumed by the Media runtime and messaging relay. This
package does not own lifecycle event semantics, broker delivery, consumer
effects, canonical job finality, Event Plane admission, or production cutover.

## Requirements and contracts

Lifecycle append must occur in the same database transaction as its owning job
or attempt transition. Claims are leased and fenced before external publication;
acknowledgement, retry/backoff, and dead-letter state are persisted separately
from job outcome. PXD-268 and
`.product-experience/pdp-1-domain-data/events.yaml#ownerEventContracts/standaloneDeliverySuccessor/eventFamilyMap`
assign the nine P1 lifecycle event meanings to the Media-native
`media_processing_lifecycle_outbox` family (V016/V018). The
`media_lifecycle_outbox` family (V011/V014) remains a separate Shared
compatibility channel; PXD-268 assigns no P1 lifecycle identity to V011 and
authorizes no forwarding, merge, deletion, backfill, or cutover between the
families. The P1 per-event map records each owning transition, current
source-bound writer, and remaining write or payload gaps; family assignment
does not mean every writer is complete.

`MediaRuntime` loads the V016 `MediaLifecycleOutboxSource` for the optional
Event Plane bridge. The V016 native feed uses separate native positions and
consumer checkpoints; Event Plane `published_at` and receipt state are not
native feed progress or consumer-effect evidence. The V011/V014
`PostgresqlMediaOutboxPublicationSource` implements the separate Shared
publication API. This source tree does not establish a deployed Shared relay,
a production single-drain configuration, or production cutover. Event Plane
projection remains source-bound only where the P1 map says so, and its
admission and consumer effects remain open.

## Architecture and design

The provider exposes runtime interfaces from `runtime-contracts` and stores
state in PostgreSQL with Flyway migrations under
`src/main/resources/db/media-runtime`. `PostgresqlMediaLifecycleOutboxSource`
claims V016 rows using `FOR UPDATE SKIP LOCKED`, publishes outside the claim
transaction, and persists fenced acknowledgement or bounded retry state.
`PostgresqlMediaOutboxPublicationSource` appends and claims the V011 family in
caller-owned transactions. Provider calls are not evidence that a broker or
consumer effect was admitted.

## Configuration and migration boundary

Provider configuration uses the repository's Media PostgreSQL/S3 runtime
environment. Migrations are append-only and applied history is authoritative;
do not reorder or rewrite V011/V014/V016/V018. Run this provider against an
isolated development store. The legacy Media process remains the only active
writer until separately verified cutover; this package does not establish a
production migration or ownership transfer.

## Example

Construct `PostgresqlMediaLifecycleOutboxSource` from the configured provider,
pass a ready `MediaLifecycleEventPublisher` to `publishPending`, then inspect
the returned attempted/published/failed counts and durable row state. A
published count represents persisted broker acceptance only. It does not mean
that a consumer applied the event or that the job is terminal.

## Testing and evidence

Use focused `PostgresqlMediaLifecycleOutboxSourceTest` and
`PostgresqlMediaOutboxPublicationSourceTest` selectors for claim fencing,
retry/dead-letter, atomic append, identity parity, and crash/lost-ack recovery.
Provider database integration tests use H2 or disposable PostgreSQL as named
by each test; LocalStack tests also require Docker. These are local development
checks and do not qualify a real production broker or cutover. See
`docs/implementation/verification/transactional-event-outbox-mandatory-surface-closure-matrix-2026-11-10.md`
for the scope matrix and evidence plan.
