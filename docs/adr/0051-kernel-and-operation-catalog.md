---
title: "Kernel modules and the operation catalog"
description: "The kernel's Gradle modules and allowed edges, the code-first operation DSL in protocol, generated schemas with a drift check, injected time, Arrow at kernel boundaries, and the Konsist rules that hold it together."
---

Status: Proposed

Refines the kernel, catalog, code style and determinism parts of [ADR 0050](0050-target-architecture.md). Storage is [0052](0052-storage-on-room.md), the HTTP gateway [0053](0053-http-gateway.md), plugins [0054](0054-plugin-host.md), harnesses and policy [0055](0055-harness-policy-and-models.md).

## Context

`protocol/src/Api.kt` declares 169 `Method<P, R>` and 25 `EventType` values: a name and two serializers, with no errors, access or streaming. Access lives in `server/rpc`'s route DSL (`handle`, `device`, `linked`), errors in `server/core`'s `ServerError` families, and nothing is generated: `gateways/kinuvo-mcp` writes its MCP handler by hand and depends on `server/core`. Time is read from `Clock.System` in about 52 places and server/core hard-codes `Dispatchers.Default`/`IO` 9 times. Konsist checks four import rules; `ModuleEdgesTest` checks Gradle edges.

## Decision

### Modules

| Module | May depend on |
|---|---|
| `protocol` | kotlinx-serialization only |
| `harness/api` | `protocol` |
| `server/kernel-api`: dispatch port, `Principal`, `Clocks`, `KinuvoDispatchers`, error mapping | `protocol`, coroutines, arrow-core |
| `server/plugin-api` | `protocol`, `harness/api`, `server/kernel-api` |
| `server/storage` (0052) | `protocol`, `server/kernel-api` |
| `server/kernel` (today's `server/core`, shrinking) | the four above |
| `server/plugin-wasm` (0054) | `server/plugin-api`, `server/kernel-api` |
| `gateways/*` | `protocol`, `server/kernel-api` (`acp-agent` also `client/sdk`) |
| `plugins/*`, `providers/*` | `protocol`, `server/plugin-api` |
| hosts `server/jvm`, `server/embedded` | anything |

`server/rpc` disappears: handlers bind inside the kernel's feature packages. The kernel never sees a harness adapter, plugin or gateway; hosts hand it the built-in harness and plugin list, as today.

### Operations

An operation is a value in `protocol`, grouped per feature:

```kotlin
object SessionOps : Operations("sessions") {
    val Send = command("send", SendParams.serializer(), SendResult.serializer(), SessionError.serializer()) {
        requires(Capability.SessionsWrite)
        doc("Send a message to a Session as a Turn, Queue or Steer.")
    }
    val Inbox = view("inbox", InboxQuery.serializer(), Inbox.serializer()) { requires(Capability.SessionsRead) }
    val Run = run("run", RunInput.serializer(), SessionError.serializer()) { requires(Capability.SessionsWrite) }
}
```

- **Kinds.** `query` (no side effects), `command`, `view` (a state snapshot followed by JSON Patch deltas), `run` (an AG-UI event stream) and `deviceCall` (the Server asks a Device). Gateways decide the transport from the kind alone.
- **Errors.** Each operation names a sealed `@Serializable` error type implementing `OperationError`, which carries a `WireErrorCode`. `invalid_params`, `forbidden`, `unavailable` and `internal` are always possible and are not declared.
- **Auth.** `requires` lists `Capability` values. Tokens carry capability sets ([0053](0053-http-gateway.md)). The dispatcher checks them once for every gateway before a handler runs, replacing `RouteAccess` and the check in `ServerRuntime.handle`. Resource scope (this user's Agents, a binding's Session) is the handler's job, through `Principal`.
- **Versioning.** The catalog has `CatalogVersion(major, minor)`. Operations carry `since` and optionally `deprecated`; a removal waits one release after its deprecation.

The kernel binds each operation exactly once (`bind(SessionOps.Send) { params -> sessions.send(principal, params) }`) inside a `Raise` of its declared error. The runtime catalog is the static one plus operations contributed by plugins (0054), named `<plugin>.<name>`. `server/kernel-api`'s `Dispatch` runs any operation for a `Principal` and returns `Either` or a `Flow`; gateways and in-process callers use only that.

### Schemas

`protocol/schema` is a JVM tool that walks the `SerialDescriptor`s of the static catalog and writes JSON Schema (2020-12, sealed types as `oneOf` on `type`), OpenAPI 3.1, and MCP tool definitions for operations marked `mcp()` to `protocol/schemas/`, which is committed. `:protocol:schema:check` runs in CI. It fails when the committed output differs from the generated output. It also fails when the change is not additive against the last release tag without a major bump: no operation or field removed unless it was deprecated, no new required field, no changed type. The gateway serves the runtime catalog, plugins included, as OpenAPI at `/v1/openapi.json`.

### Time and dispatchers

`Clocks` (`clock: Clock`, `time: TimeSource.WithComparableMarks`) and `KinuvoDispatchers` (`default`, `io`) are constructor parameters of everything in the kernel, storage and plugin host. Hosts pass the system ones. Tests pass ones built on the `TestScope` scheduler, so time, timers and Room queries all advance virtually.

### Arrow at boundaries

- Kernel services use `context(_: Raise<E>)` with the feature's sealed error. `Either` appears only as a stored or passed value.
- `Dispatch` is the one place that runs `either {}`, maps errors to `WireError`, maps unexpected exceptions to `internal` with the trace id, and rethrows `CancellationException`.
- Reducers are pure `(state, event) -> state` functions. An impossible event is an invariant violation, not a raised error.
- Edges stay plain Kotlin and are translated where they enter the kernel: plugin results and `PluginFailure`, Room and SQLite exceptions (a constraint violation becomes `conflict`), and harness adapters.

### Konsist rules

`ModuleEdgesTest` and `ArchitectureTest` move to `testing/architecture` and add:

1. `kinuvo.kernel..` imports no `kinuvo.plugins`, `kinuvo.providers`, `kinuvo.gateways`, `harness.builtin|acp|remote` or ktor server package.
2. Gateways import only `kinuvo.protocol`, `kinuvo.kernel.api`, ktor and, for `acp-agent`, the SDK.
3. Outside hosts and the real `Clocks`/`KinuvoDispatchers`, no `Clock.System`, `Dispatchers.*`, `GlobalScope`, `runBlocking` or `Thread.sleep`.
4. A test suite that uses real time (`testScope(false)`, sockets, a CIO engine, `Dispatchers.IO`) is annotated `@RealTime`.
5. `protocol` imports no coroutines, ktor or IO, and every `OperationError` is `@Serializable`.
6. No `runCatching` in `kinuvo.kernel..`; use `Either.catch`.
7. Plugin and provider modules import only `kinuvo.protocol`, `kinuvo.harness.api`, `kinuvo.server.plugin` and `kinuvo.kernel.api`.

## Consequences

- One declaration gives a typed SDK call, a gateway route, a schema and an access rule. Forgetting any of them is a compile or test failure, not a review comment.
- Errors become part of the public contract, so adding an error case is a catalog change.
- About 400 `TestBalloon` suites need `@RealTime` or a move to virtual time.

## Migration

Each step keeps CI green and deletes what it replaces.

1. **Catalog DSL.** Add `Operations`, the kinds, `Capability` and `OperationError` to `protocol`. Convert `Api` mechanically, deriving each access level from today's route access, and delete `Method`/`EventType`. `RouteTable` takes operations. `RouteCompletenessTest` checks the new catalog.
2. **Declared errors.** Each feature's `ServerError` family becomes the declared `OperationError` of its operations. `Rpc.respond` maps by code.
3. **Clocks and dispatchers.** Add `server/kernel-api` with `Clocks` and `KinuvoDispatchers` and thread them through `server/core`. Add Konsist rule 3, with a temporary exception list that shrinks to empty within this step's PR series.
4. **Schemas.** Add `protocol/schema`, the committed output and the CI check.
5. **Kernel.** Rename `server/core` to `server/kernel`. Fold `server/rpc`'s route files into `bind` calls in the feature packages and delete `server/rpc`. Add `Dispatch`. Create `testing/architecture` with the rules above.
6. **MCP gateway.** Rename `gateways/kinuvo-mcp` to `gateways/mcp`, drop its `server/core` edge, and serve generated tool definitions through `Dispatch`.
7. **`@RealTime`.** Annotate or convert the real-time suites, then turn rule 4 on.
