---
title: "Storage on Room KMP"
description: "Operational state in one SQLite database through Room KMP, documents in files: an append-only Session log with tombstones, rebuildable projections, authoritative operational tables, durable subscriptions outside the writer, plugin storage per installation, and receipt-based imports."
---

Status: Proposed

Refines the storage part of [ADR 0050](0050-target-architecture.md). Injected sources come from [0051](0051-kernel-and-operation-catalog.md), the plugin port from [0054](0054-plugin-host.md), and views ([0053](0053-http-gateway.md)) read the projections.

## Context

State is about twenty files. Readers load whole JSONL transcripts. Truncation rewrites a span: records, Details and sometimes Settings stay, and the rest becomes `Discarded`, which admission and child-result reconciliation ignore. The inbox and execution recovery are sidecar files, and nothing has a schema version.

## Decision

**Split.** Operational state lives in one SQLite database through Room KMP, with the bundled driver on every platform, one writer and short immediate transactions. Documents and blobs stay files, whether the owner or the Server writes them: configuration, Identity, Soul, Memory, User Notes, Heartbeat, Skills, the Knowledge vault, and Artifact and attachment content. Their metadata is state.

**Session log.**

- Entries are appended with their per-Session position, a Server-wide sequence, stable id, type and run id.
- Bodies stay JSON, because `SessionEntry.Unknown` encodes only as JSON.
- Rows are never updated except by the purge below.

**Tombstones.**

- Truncation appends a tombstone naming the discarded range. What stays visible is what stays today.
- Discarded entries are excluded from history, catch-up, prompts, handoffs, admission, child-result reconciliation, plugin delivery and exports.
- Their payloads are kept for an explicit retention period, then purged: the row keeps its position, type and identity, and loses its body.
- Deleting a Session, a delivered Hidden Session included, deletes its rows at once.

**Two kinds of table.**

- *Log-derived projections* (Session summary, runs) are rebuildable. Pure reducers update them in each append's transaction. A discard recomputes the affected Session's projections from its remaining entries inside the discard transaction. Tests check that a rebuild equals incremental maintenance across appends, discards, deletes, imports and restarts.
- *Operational tables* (inbox, execution bindings, subscriptions, users, Devices, tokens, Teams) are authoritative. Each change is a named command in one transaction, optionally with a log append.

**Inbox settlement.** A claim is acked in the transaction that records its durable outcome: the built-in loop logging the input, the `queued_message_failed` Notice, or an external harness's recorded acceptance (ADR 0049). An uncertain external acceptance settles at most once through `submission_uncertain`. Only an adapter that is idempotent by submission id may resend.

**Durable subscriptions.**

- Each consumer has a cursor, and deliveries are keyed by consumer and sequence.
- Handlers run outside the writer transaction and return bounded staged mutations. One transaction checks the cursor is unchanged, applies them, advances the cursor and appends external effects to an outbox. Effects are sent from the outbox, idempotent by delivery key.
- Repeatedly failing events are parked, the owner is told, and they can be retried.
- Deleted Sessions' entries are skipped.
- Pending interactions become log records, so Notifications is a durable consumer.

**Plugin storage.** Each installation instance owns tables declared in its manifest: typed columns, keys, indexes, quota and declarative migrations. The host owns the DDL. Access is a structured port with bounded queries over declared indexes, and no SQL text.

**Migrations.** Room schemas are exported and committed, and a test migrates every exported version to the current one. A failed plugin migration leaves the instance inactive with its tables intact.

**Imports.**

- Each store imports in one transaction together with its *import receipt*. A store with no receipt imports at start, so a rolled-back import retries and later stores are picked up.
- After the receipt, sources are archived by copy, verify and delete, which resumes after a crash. A validation failure keeps the sources and names the store.
- Archives are owner-only, and deleting a Hidden Session deletes its archived copy.
- Fixtures cover legacy execution registrations and checkpoints, inbox claims, unknown entries and partial imports.
- An importer is removed only after a documented upgrade path. A home with unimported files refuses to start and names the release that imports them.

**Feature stores.** Files of features that become plugins stay authoritative until their plugin takes ownership. The import receipt is the single switch of authority.

**Tests.** Kernel and `TestServer` tests use an in-memory database on the test dispatcher. WAL, process death, file locks and imports get targeted `@RealTime` tests.

## Consequences

- Reads become range queries.
- Built-in delivery loses its double-delivery window. External delivery is as safe as the adapter.
- Plain-text transcripts go. An export that omits discarded entries replaces them.

## Migration

1. **Room bring-up.** The database, schema export, the migration test and in-memory tests; no data yet.
2. **Session log cutover.** The log, projections, tombstones and the Session import. Delete the Session parts of `FileStore`, `InMemoryStore` and the summary cache.
3. **Inbox and bindings cutover.** Settlement as above and their imports. Delete the sidecar journals and memory fakes.
4. **Ownership model.** Users, roles, Devices and capability-scoped token records, before any transport issues scoped credentials (0053).
5. **Teams.**
6. **Subscriptions.** Durable subscriptions, the outbox, interaction records, and Notifications as a consumer.
7. **Plugin stores.** Per-store imports as plugins take ownership (0054).
8. **Importer removal.** After each documented release window.
