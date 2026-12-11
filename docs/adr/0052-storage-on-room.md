---
title: "Storage on Room KMP"
description: "One SQLite database per Server through Room KMP: an append-only Session log with a global sequence, projections and the run inbox written in the same transaction, durable subscription cursors, plugin-namespaced tables, exported-schema migrations and in-memory tests in virtual time."
---

Status: Proposed

Refines the storage part of [ADR 0050](0050-target-architecture.md). Module edges and `KinuvoDispatchers` come from [0051](0051-kernel-and-operation-catalog.md). Plugin tables are reached through the port in [0054](0054-plugin-host.md). Views served from projections are in [0053](0053-http-gateway.md).

## Context

State lives in about 20 files under `~/.kinuvo`, written with `writeAtomically`: temp file then rename, with no fsync. Session transcripts are JSONL. `FileStore.append` appends to the file without atomicity, while truncation and `appendAll` rewrite the whole file. Every reader loads the whole file: subscribe, history, `admitted`, `reportedChildren` and recovery. Session listing scans directories. Session metadata comes from replaying `Details` and `Settings` entries, cached per mtime.

The run inbox (`.runinbox.json`) and execution recovery (`.execution.json`) are separate files beside the log. That is why ADR 0048 has a window in which a message can be delivered twice. Teams, Workflows, Board, Routines, Devices and Reflection progress are whole-file JSON rewritten on every change. Nothing has a schema version. Tests use real temp folders.

## Decision

**One database.** `server/storage` opens `<home>/kinuvo.db` through Room KMP with the bundled SQLite driver on JVM, Android and iOS, so every platform runs the same SQLite version and JSON1. It uses WAL and one writer connection, and every write is an immediate transaction. Room's query context is `KinuvoDispatchers.io`.

**Session log.**

```
session(id PK, agent_id, user_id, parent_id, team_id, created_at)
session_log(gseq INTEGER PK AUTOINCREMENT, session_id, seq, entry_id, type, run_id, at, body TEXT,
            UNIQUE(session_id, seq), UNIQUE(session_id, entry_id))
```

- `body` is the entry in `ProtocolJson`, so `SessionEntry.Unknown` round-trips.
- `type` and `run_id` are extracted columns for indexes.
- `seq` keeps the per-Session positions clients know. `gseq` orders the whole Server and is what durable cursors point at.
- The DAO only inserts, and a trigger aborts any `UPDATE` or `DELETE` that does not go through Session deletion.
- Truncation (ADR 0047) appends a `discarded(from, to)` entry instead of rewriting rows. Readers and projections hide the range, and a client's `rewrite` watermark becomes that entry's `gseq`.
- Positions never repeat, by construction. Deleting a Session, a Hidden Session after delivery included, deletes its rows.

**Projections in the same transaction.** `appendEntries(session, entries)` is the only write path. Inside its transaction it runs every kernel projection, a pure reducer `(row, entry) -> row` over its own table:

- `session_summary`: title, Settings, Details (Settled, Unread, favourite), counts, last activity. It replaces `FileStore.summaries` and the directory scan.
- `run`: id, kind, connection, start and end, outcome, usage. It replaces scanning for `RunStarted`/`RunEnded`.
- `execution_binding`: native session reference, last-seen `seq`, generation. It replaces `.execution.json` and `execution-catalog.json`.
- `inbox_message`, `inbox_owed`, `inbox_state`: the run inbox of ADR 0048.

A claim is acked in the same transaction that logs its user message or `ToolReport`. A Server that dies after `RunStarted` and before the input is logged therefore leaves the claim unacked, and nothing is delivered twice. `kinuvo db rebuild` replays the log through the reducers, and a test checks that the replay equals the incremental result.

**Durable subscriptions.**

```
subscription(id PK, owner, filter, cursor_gseq, updated_at)
```

- Each consumer (a kernel feature, or a plugin per 0054) reads rows after its cursor that match its filter (entry types, Session scope). Its writes and the cursor advance commit in one transaction.
- Delivery is at least once, and effects inside the database happen exactly once. Effects outside it (a Notification, an HTTP call) must be idempotent by `gseq`.
- After each commit the writer publishes the latest `gseq` on an in-memory `StateFlow` to wake consumers. Nothing polls.

**Plugin tables.**

- A plugin declares tables in its manifest with typed columns, keys, indexes and a schema version, plus ordered migrations. The host creates them as `p_<plugin>__<table>` in the same database.
- Plugins reach them only through the storage port: structured get, put, query and delete, no SQL text. The port therefore works for WASM as well as Kotlin, and the host can enforce the namespace.
- Port writes made while a plugin handles a durable event join that event's transaction.
- Uninstalling a plugin drops its tables after the admin confirms.

**What stays a file.** Documents the owner edits stay files: `config.yaml`, `agent.yaml`, Identity, Soul, Memory, User Notes, Heartbeat, Skills, the Knowledge vault, and the content of Artifacts and attachments. Their metadata moves to tables. Secrets stay in the keychain, and `execution-links-private.json` moves there too.

**Migrations.** `@Database(exportSchema = true)` writes schemas to `server/storage/schemas/`, which is committed. Every version bump adds a migration or an `AutoMigration`. A test walks every exported version to the current one with Room's migration helper. Plugin migrations run at activation in one transaction, and a failure leaves the plugin inactive with its old tables intact.

**Import.**

- On first start with no database, an importer reads the old files into it inside one transaction.
- The old files then move to `<home>/legacy-<date>/`. A failed import leaves both the files and the empty database in place and the Server refuses to start, with the error in the logs.
- Each importer is deleted one release after it ships.
- Stores of features that become plugins (Routines, Workflows, Board, local tasks, Knowledge changes, Artifact metadata, Reflection progress) stay files until their plugin moves under 0054, which imports them into its own tables. Nothing is imported twice.

**Tests.**

- `TestServer` and kernel tests use `Room.inMemoryDatabaseBuilder` with the bundled driver, and the query context is the test dispatcher. Storage runs in virtual time with no temp folders.
- `InMemoryStore`, `MemoryInboxJournal` and `MemoryExecutionRecovery` are deleted.
- On-disk behaviour (WAL, crash between transactions, the importer) is covered by a few `@RealTime` suites on a temp file.

## Consequences

- Reads become range queries, so subscribe and history stop loading whole transcripts, and Sessions list without touching every file.
- ADR 0048's double-delivery window closes, and ADR 0049's `RunStore` writes become transactions.
- Plain-text transcripts go away. `kinuvo db export <session>` writes JSONL for anyone who wants it.
- Room and KSP join the build of `server/storage`, and the bundled driver adds about 1–2 MB per platform.

## Migration

1. **Database and Session log.** Add `server/storage` with Room, the bundled driver and the schema export, and open it in both hosts. Move `session` and `session_log`, `session_summary` and `run` there, together with the JSONL importer. Truncation becomes the appended `discarded` entry. Delete the Session parts of `FileStore`, `InMemoryStore` and the summary cache.
2. **Inbox and bindings.** Move the inbox and binding tables, with the claim acked in the log transaction. Delete `FileInboxJournal`, `ExecutionStorage`, its legacy `execution-sessions.json` migration and the memory fakes.
3. **Devices and users.** Add users, roles and Devices with capability-scoped token hashes (0053), replacing `server-devices.json`. Remote link secrets move to the keychain.
4. **Teams.** Move `teams.json` to tables, with each Team's shared log as entries.
5. **Durable subscriptions.** Add the subscription table and move Notifications and push to cursors.
6. **Plugin table port.** Lands with step 3 of [0054](0054-plugin-host.md).
7. **Importer removal.** One release after each step, delete its importer.
