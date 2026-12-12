---
title: "Kernel modules and the operation catalog"
description: "Kernel module edges, the code-first operation catalog with a data form for plugin operations, generated schemas with a compatibility check, a narrow invocation contract for gateways, injected time, ids and randomness, Arrow at kernel boundaries, and Konsist enforcement."
---

Status: Proposed

Refines the kernel, catalog, code style and determinism parts of [ADR 0050](0050-target-architecture.md). Related ADRs: storage is [0052](0052-storage-on-room.md), the HTTP gateway [0053](0053-http-gateway.md), plugins [0054](0054-plugin-host.md), harnesses and policy [0055](0055-harness-policy-and-models.md).

## Context

Today an RPC method is a name and two serializers. Errors, access and schemas sit elsewhere or nowhere, and the MCP gateway is hand-written against `server/core`. Durable state depends on ambient time, zone and randomness: Session ids come from local time and a random suffix.

## Decision

### Modules

| Module | Depends on |
|---|---|
| `protocol` | serialization only |
| `protocol/runtime`: the invocation contract (invoke an operation or open its stream with an opaque credential; get a result, a `WireError` or events) | `protocol`, coroutines |
| `harness/api` | `protocol` |
| `server/plugin-api` | `protocol`, `harness/api` |
| `server/storage` | `protocol` |
| `server/kernel` (today's `server/core`) | the four above |
| `server/host`: binds the kernel's dispatcher to `protocol/runtime`; the in-process gateway; keeps `Principal` and Arrow behind it | `server/kernel`, `protocol/runtime` |
| `harness/builtin` (hosts inject it as an execution factory), `harness/acp` | `harness/api`, `protocol` |
| `harness/remote` | the same; reaches another Server through a Remote transport port that hosts implement over `client/sdk` |
| `gateways/http`, `gateways/mcp` | `protocol`, `protocol/runtime` |
| `gateways/acp-agent`, a client | `client/sdk` |
| `client/*` | `protocol`, `protocol/runtime` |
| `plugins/*`, `providers/*` | `protocol`, `harness/api`, `server/plugin-api` |
| `server/jvm`, `server/embedded` | anything |

ACP and Remote gain `server/plugin-api` when they become plugins (0055). Teams stay in the kernel with Sessions, which refines 0050, where they are unlisted.

### Operations

An operation declares:

- a kind: query, command, view (snapshot then deltas), run (AG-UI events) or device call;
- params and result types;
- a sealed error type carrying a `WireErrorCode`;
- required `Capability` values;
- `since`, and optionally `deprecated`;
- for commands, its retry semantics: naturally idempotent, submission-id deduplicated, keyed (0053), or never (no automatic resend after an uncertain outcome, until the gateway stores keys and original results).

The kernel binds each operation exactly once, and a test fails otherwise.

Every operation also has a data form, its descriptor: name, kind, capabilities, version and the JSON Schemas of its types. Kotlin operations derive it from their serializers. Plugin operations without Kotlin serializers, WASM ones included, supply it, and the gateway validates their params against it. The runtime catalog is the static descriptors plus those of active plugins.

### Compatibility and schemas

Compatibility follows how clients really decode: unknown keys are ignored, unknown enum values fall back where tolerated, and unknown Session entries are kept as `Unknown`. Within a major version, a change may only add:

- operations;
- optional fields with defaults;
- enum values, where the field tolerates unknowns;
- sealed variants, where the reader has an unknown fallback.

A removal is deprecated for one release, then needs a major bump. JSON Schema, OpenAPI and MCP tool definitions are generated and committed. CI fails on drift, and on a break against the last release that has no major bump.

### Auth and errors

The kernel's dispatcher is the single authorisation point: it checks an operation's capabilities against the caller's credential. Resource scope is checked inside the operation.

Kernel services raise their feature's sealed error through `Raise`. Only the dispatcher runs `either`: it maps errors by code, maps unexpected exceptions to `internal` with a trace id, and never swallows cancellation. Reducers are pure. Edges stay plain Kotlin and are translated where they enter the kernel: plugins, Room and SQLite, harness adapters.

### Determinism

Time, time zone, ids, randomness (jitter included) and dispatchers are injected wherever they affect durable state, ordering or retries. Tests are virtual by default. `@RealTime` marks wall time or external resources, and live suites stay behind their environment gate. File locks, process death, plugin callbacks and runtime limits get targeted `@RealTime` tests.

### Konsist

Konsist rules, in `testing/architecture` beside the edge test, enforce:

- the import edges above;
- no ambient clock, zone, random, dispatcher, `GlobalScope`, `runBlocking` or sleep outside hosts and real providers;
- `@RealTime` on tests that use real resources;
- no IO in `protocol`;
- no `runCatching` in the kernel.

Rules match qualified and aliased uses, not only imports, and are enabled per module once it complies.

## Consequences

One declaration gives a typed SDK call, a route, a schema and an access rule. Error types become public contract. Several hundred suites must be classified.

## Migration

1. **First family.** Add the DSL, descriptors and declared errors, and move one feature family and its callers through the existing route table.
2. **Remaining families** (done). Every operation and Server-sent event is declared in a family with its capabilities, and `Method`, `EventType` and `Api` are gone. HTTP and Direct transports use bootstrap (ADR 0053); the legacy WebSocket handshake keeps a typed runtime handler outside the advertised catalog.
3. **Injected sources.** Inject time, zone, ids, random and dispatchers, with the rule turned on per module.
4. **Schemas** (done). Add schema generation and the compatibility check.
5. **Kernel.** Rename `server/core` to `server/kernel`, fold the route registry into bindings, and add `server/host`, `protocol/runtime` and `testing/architecture`.
6. **MCP gateway.** Move it onto `protocol/runtime` and drop its `server/core` edge.
7. **Test categories.** Classify the real-time suites and enforce `@RealTime`.
