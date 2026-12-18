---
title: "Storage on Room KMP"
description: "Operational state in one SQLite database through Room KMP, documents in files: an append-only Session log with tombstones, rebuildable projections, authoritative operational tables, durable subscriptions outside the writer, plugin storage per installation, and receipt-based imports."
---

Status: Proposed

Refines the storage part of [ADR 0050](0050-target-architecture.md). Injected sources come from [0051](0051-kernel-and-operation-catalog.md), the plugin port from [0054](0054-plugin-host.md), and views ([0053](0053-http-gateway.md)) read the projections.

## Context

State is about twenty files. Readers load whole JSONL transcripts, truncation rewrites spans in place, the inbox and execution recovery are sidecars, and nothing has a schema version.

## Decision

**Split.** Operational state lives in one SQLite database through Room KMP, with the bundled driver on every platform, one writer and short immediate transactions. Documents and blobs stay files, whoever writes them: configuration, Agent documents (Identity, Soul, Memory, User Notes, Heartbeat), Skills, the Knowledge vault, Artifact and attachment content.

**Session log.**

- Entries are appended with their per-Session position, a Server-wide sequence, stable id, type and run id.
- Bodies stay JSON, because `SessionEntry.Unknown` encodes only as JSON.
- Rows are never updated except by the purge below.

**Tombstones.**

- Truncation appends a tombstone naming only the discarded positions. Run and decision records and Details are never discarded; Settings survive when the truncation keeps them (`keepSettings`, as for silent Routine runs).
- Discarded entries are excluded from history, catch-up, prompts, handoffs, admission, child-result reconciliation, plugin delivery and exports.
- Their payloads are kept for an explicit retention period, then purged: the row keeps its position, type and identity, and loses its body.
- Deleting a Session, a delivered Hidden Session included, deletes its rows at once.

**Two kinds of table.**

- *Log-derived projections* (Session summary, runs) are rebuildable. Pure reducers update them in each append's transaction. A discard recomputes the affected Session's projections from its remaining entries inside the discard transaction. Tests check that a rebuild equals incremental maintenance across appends, discards, deletes, imports and restarts.
- *Operational tables* (inbox, execution bindings, subscriptions, users, Devices, tokens, Execution grants, grant Session ownership, Teams) are authoritative. Each change is a named command in one transaction, optionally with a log append.

**Inbox settlement.** A claim is acked in the transaction that records its durable outcome: the built-in loop logging the input, the `queued_message_failed` Notice, or an external harness's recorded acceptance (ADR 0049). An uncertain external acceptance settles at most once through `submission_uncertain`. Only an adapter that is idempotent by submission id may resend.

**Durable subscriptions.**

- Each consumer has a cursor, and deliveries are keyed by consumer and sequence.
- Handlers run outside the writer transaction and return bounded staged mutations and effects. Side effects (submits, HTTP, model calls with external effect) are never issued directly: one transaction checks the cursor is unchanged, the event isn't discarded and the consumer's grants aren't revoked, then applies the mutations, advances the cursor and appends the effects to an outbox, sent idempotently by delivery key.
- A cancelled or timed-out handler commits nothing and is redelivered. A cancelled outbox effect settles as done, failed or uncertain, never silently dropped.
- Repeatedly failing events are parked for the owner to retry; deleted Sessions' entries are skipped.
- Pending interactions become log records, so Notifications is a durable consumer.

**Plugin storage.** Each installation instance owns tables declared in its manifest: typed columns, keys, indexes, quota and declarative migrations. The host owns the DDL. Access is a structured port with bounded queries over declared indexes, and no SQL text.

**Migrations.** Room schemas are exported and committed, and a test migrates every exported version to the current one. A failed plugin migration leaves the instance inactive with its tables intact.

**Imports.**

- Each store imports in one transaction together with its *import receipt*. A store with no receipt imports at start, so a rolled-back import retries and later stores are picked up.
- After the receipt, sources are archived by copy, verify and delete, which resumes after a crash. A validation failure keeps the sources and names the store.
- Archives are owner-only, and deleting a Hidden Session deletes its archived copy.
- Fixtures cover legacy execution records, inbox claims, unknown entries and partial imports.
- An importer is removed only after a documented upgrade path. A home with unimported files refuses to start and names the release that imports them.

**Feature stores.** Files of features that become plugins stay authoritative until their plugin takes ownership. The import receipt is the single switch of authority.

**Tests.** Kernel and `TestServer` tests use an in-memory database on the test dispatcher. WAL, process death, file locks and imports get targeted `@RealTime` tests.

## Session log decisions

- A tombstone is a row in the log with a negative position, so it takes none; entries keep dense positions. Discarded entries read back as `Discarded` placeholders at their positions, so clients keep their position arithmetic and no payload leaves storage.
- Identities are enforced by the writer over live entries, not by a unique index, so a discarded identity can be appended again.
- The summary is the only projection: no separate runs store exists yet, so a runs projection waits for its first reader.
- The purge is `SessionLogStore.purge(before)`. Wiring it to a retention setting and a schedule is future work.
- The Session store imports as one store (`sessions`). Sources are archived under `archive/sessions/<agent>/`; an archive that fails verification fails start and keeps the sources. A deleted hidden Session also deletes its archived copy.
- Catch-up and history still decode a Session's whole log; range queries are future work.

## Inbox and bindings decisions

- `inbox_record` and `execution_binding` each store one row per Session, keyed by Session id, with the host's encoded record as an opaque JSON `body` column alongside a structured `agent_id`. Storage cannot import `core`'s `InboxRecord`/`ExecutionRecovery` types (module layering), so these tables mirror the old sidecar files exactly: storage persists bytes, `core` owns the serialization, same as `SessionLogStore` already does for protocol-level entries.
- `InboxJournal` and `ExecutionRecoveryStore` are `suspend` interfaces now, since every Room write goes through a suspend transaction. `RunInbox`'s fast in-memory lock stays a synchronous `Lock`; only the outer lock serializing journalled writes became a `kotlinx.coroutines.sync.Mutex`.
- `ExecutionCoordinator` no longer loads its records at construction (that call is now suspend, and its constructor isn't); it starts empty and relies on its existing `reload()`, which `ServerRuntime.start()` already called before `recover()`.
- Each store (`inbox`, `execution`) imports its legacy sidecars in one transaction with its own import receipt, then archives sources by copy, verify, delete, exactly like `SessionImport`. The old sidecar corruption/identity-mismatch/duplicate-file detection that lived in the file-based `ExecutionStorage.load()` has no replacement: Room enforces one row per Session id, so that class of corruption doesn't recur the same way, and a row whose body fails to decode now surfaces as a decode error rather than a silently skipped sidecar.
- **Inbox settlement (0053 step 7C).** Queued native admission now commits the run's start/input, inbox ack and submission consumption link in one Room transaction. External admission commits the start/input recovery checkpoint, inbox ack and link together; after a crash, execution recovery materializes the checkpoint in the Session log without resending it. Failed delivery commits its failure Notice, ack and receipt outcome together; cancellation commits queue removal and its receipt outcome together. Shutdown before native composition atomically discards the attempt's input, clears its consumption link and requeues it. These paths close the former two-transaction gap between durable outcome and inbox settlement. The external harness boundary still has an uncertain-acceptance window; this transaction cannot make an external side effect exactly once.

## Ownership decisions

- Three authoritative tables: `users` (id, name, role, created at), `devices` (id, user, name, paired at, last seen, tools, expiry, plus the push subscription and Tailcat phone, which belong to the Device) and `tokens` (id, the SHA-256 of the token, subject Device, capability set, created at, expiry, revoked at). Raw tokens are never stored.
- Roles are `Owner` and `Member`. Exactly one Owner exists, created by the first import or pairing; every Device belongs to it. Members are future work.
- A Device's token holds `{Device}`, plus `{Management}` when its pairing code was a management code (the old `management` flag). A Caller's capabilities are its token's set.
- Pairing, rotation, revocation, last seen, tools and push are named commands in one transaction each. Rotation revokes the old token and keeps it as the Device's one revoked record; revoking a Device deletes it and its tokens.
- The Devices file (`server-devices.json`) imports once under the import store `devices`, then is archived under `archive/devices/`, as the other stores.
- `DeviceAuth` keeps pairing codes, the Tailcat window and session tokens in memory. It reads Devices and tokens from a snapshot that each command refreshes, so authentication stays synchronous, and loads it when the runtime starts. Its writes (`authenticate`, `rotate`, `revoke`, `setTools`, `setPush`) are `suspend`.
- A connection's capabilities are read once at Connect. While a rotation commits the connection counts as valid, so it never sees its own credential revoked before it holds the replacement.
- Future work: user management operations, Member permissions and additional scoped credentials issued over HTTP.

## Execution grant storage

- `execution_grants` holds stable identities, unique names, token hashes, current Agent scopes, explicit expiries and tunnel phones. `execution_grant_sessions` binds each grant-created Session to its grant identity and Agent. Both share the Session log's database and writer; `KinuvoDatabase.transaction` can commit Session creation and ownership together.
- Rotation updates the existing identity; revocation deletes the grant and its ownership bindings, leaving the Sessions themselves intact. Renewal changes only the hash and expiry. Session deletion removes its ownership binding in the log's transaction.
- Schema 7 adds these tables through a Room auto-migration. Inbound grants have no import: legacy secret-file entries are ignored and owners re-grant. Outbound link and tunnel secrets remain in private file storage.

Native and external queued admission commit inbox removal, consumption and their run input or recovery checkpoint in one transaction. Cancelling or failing waiting input commits its durable outcome with removal. Recovery never resends input already settled by that transaction.

## Remote Policy ceiling

Grant-created Sessions store their confirmed origin ceiling in the initial transaction alongside ownership. The ceiling remains in Session settings across restarts and later settings changes. A queued submission uses that same durable ceiling when it is consumed; a request carrying another ceiling is refused before admission. No inbound credentials or Trust rules are imported.

## Submission consumption storage

- Schema 8 adds nullable consuming-run, attempt, outcome and failure-reason fields to `submission_receipt`. Admission fields remain immutable on settlement, so every retry receives the same original receipt. The link survives transcript truncation and restarts, subject to the receipt's existing 256-per-Session and 24-hour retention bounds.
- Settlement updates by Session and internal queue identity, rather than public submission id. Eviction removes the link with its receipt; a delayed settlement cannot resurrect it or update a later admission that reuses the public id. Existing receipts migrate with no inferred consumption link.

## Consequences

Reads become range queries. Built-in delivery loses its double-delivery window; external delivery is as safe as the adapter. An export omitting discarded entries replaces plain-text transcripts.

## Migration

1. **Room bring-up.** The database, schema export, the migration test and in-memory tests; no data yet.
2. **Session log cutover** (done). The log, projections, tombstones and Session import; delete the file and memory Session stores.
3. **Inbox and bindings cutover** (done). Settlement and imports; delete the sidecars and fakes.
4. **Ownership model** (done). Users, roles, Devices and capability-scoped token records, before any transport issues scoped credentials (0053).
5. **Teams.**
6. **Subscriptions.** Durable subscriptions, the outbox, interaction records, and Notifications as a consumer.
7. **Plugin stores.** Per-store imports as plugins take ownership (0054).
8. **Importer removal.** After each documented release window.
