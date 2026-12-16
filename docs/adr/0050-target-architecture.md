---
title: "Target architecture: a small kernel with everything else as plugins"
description: "The architecture Kinuvo moves to without keeping compatibility: one kernel, one operation catalog, an HTTP/AG-UI gateway, our own harness model, plugins for features, SQLite through Room, and deterministic tests."
---

Status: Accepted. Later ADRs refine each area; the earlier decisions are in the [archive](archive/README.md).

## Context

Server features, transports and harness behaviour grew inside `server/core`, each with its own routes, storage and lifecycle. Breaking changes and a large migration are acceptable to get a structure that third parties can extend later.

## Decision

**Audience and topology.** A Server is shared by a small team or family now (users and roles in the kernel) and is shaped to become a platform for third-party plugins and clients later. Each user has one long-running Server. An app may host a Server in-process; it is a Server with its own capabilities, not a fallback.

**Kernel.** Users and roles, Agents, Devices, secrets, Sessions and their log, the SessionRunner and run inbox, sub-agents, the policy engine, the operation catalog, the plugin host, durable subscriptions, the scheduler, storage and the `Models` service (title generation, workflows, reflection). Everything else is a first-party plugin on the same plugin API as third parties: routines, workflows, board, knowledge, artifacts, voice, browser, reflection, skills, device tools, computer use, model provider implementations and every harness adapter except the built-in one.

**Operation catalog and gateways.** Operations and their types are defined once, code first, as `@Serializable` Kotlin plus a small operation DSL in `protocol`. JSON Schema, OpenAPI, MCP tool definitions and plugin message schemas are generated from it, with a CI check for drift. Gateways map the catalog and contain no hand-written routes:
- one HTTP gateway: AG-UI runs over SSE, Kinuvo extensions as `CUSTOM` events and `STATE_SNAPSHOT`/`STATE_DELTA`, other operations as request/response. The WebSocket transport is removed (ADR 0053 step 8); calls from the Server to a Device are SSE events answered by POST;
- MCP, ACP-as-agent and in-process.

The catalog has a major version and capabilities negotiated on connect; changes within a major are additive, and removals are deprecated for one release first.

**Clients.** The Server owns read models. Clients subscribe per view (snapshot, then deltas) and keep a cache for offline use and fast start.

**Harnesses.** Kinuvo's own model of runs, turns, items, approvals and sub-agents is the core. Adapters: the built-in loop (ours, over a `ModelClient` port; Koog sits behind one provider adapter at most), Claude Code over its `stream-json` protocol, Codex over app-server, Kinuvo Remote over another Server's HTTP gateway, and ACP for the long tail.

**Policy.** One engine decides every tool call, including harness-native ones, from the Agent's Risk, the tool category and the tool's declared requirement; an MCP tool's own "requires approval" always wins. Harness permission modes are derived from it and never grant more.

**Plugins.**
- Contributions: tools, catalog operations, harness adapters, model providers, triggers, settings schemas, UI surfaces.
- Ports: submit to a Session, read the log, own storage, secrets, allow-listed HTTP.
- Events: durable subscriptions with a cursor over the log for anything that changes state; a live bus for UI and telemetry.
- Tiers: first-party Kotlin in-process, WASM through Chasm, MCP servers for tools only. Kotlin and WASM share one message ABI (`handle(bytes)` / `call(bytes)`, catalog types in CBOR); a Component Model binding can follow without changing the types.
- Each plugin declares a capability manifest (network hosts, secrets, Session scopes, tool Risk categories, events, UI surfaces) that an admin approves; the host enforces it on every port call.
- Settings are a schema every client renders natively; custom UI uses artifact web views.

**Storage.** SQLite through Room KMP on every platform. The Session log is an append-only table; projections update in the same transaction; plugins get namespaced tables; subscription cursors live in the database.

**Auth.** Each user pairs their own Devices. Tokens are scoped to user, Device and capabilities. Harness bindings and plugins get short-lived tokens scoped to their Session or binding. One authorisation check in the kernel serves every gateway.

**Code style.** Domain and kernel code use Arrow `Raise`/`Either` for failures and pure reducers (state + event → state), consistently. Edges (plugins, SDKs, platform interop) stay plain Kotlin and are translated at the boundary.

**Determinism.** Clocks and dispatchers are injected. Tests run in virtual time with no real threads, sleeps or sockets unless marked `@RealTime`. Konsist enforces this, plus the layering: the kernel never depends on features or plugins, and gateways depend only on the catalog.

**Observability.** OpenTelemetry spans for runs, turns, tool calls, plugin calls and gateway requests, with trace ids on log entries. Export is opt-in.

**Packaging and tooling.**
- Desktop and CLI share one jlink runtime; the CLI is a self-contained launcher that can host a Server, and macOS may grant Reminders to the terminal.
- Android uses two flavour dimensions, `client`/`embedded` and `play`/`sideload`; computer use ships only in `sideload`.
- Build steps are Gradle tasks, running things is a mise task, and anything else is a Kotlin script.

## Build order

Work lands in this repository, each step usable on its own, deleting the code it replaces:
1. kernel and operation catalog;
2. Room storage;
3. HTTP/AG-UI gateway;
4. plugin host;
5. features move to plugins one at a time.

Clients switch to the new gateway once enough of it exists.

## Consequences

- Old routes, the WebSocket RPC, file stores and the gradual harness migration planned in ADR 0049 are removed rather than kept alongside.
- Most archived ADRs describe structure this replaces. Their reasoning still applies where a new ADR doesn't say otherwise.
- Each area gets its own ADR before code: kernel and catalog first, then storage.
