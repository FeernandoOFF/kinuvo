---
title: "Protocol schemas"
description: "How the committed protocol schemas are generated and what the compatibility check enforces."
---

The operation catalog (`protocol/src/operation/Catalog.kt`) generates the contract files in `protocol/schema/`. They are committed so that reviewers see every wire change as a diff. The JVM tooling lives in `protocol/runtime` so it can also describe the HTTP stream envelopes; the `:protocol:*Schemas` tasks forward to it.

| File | Contents |
|---|---|
| `catalog.json` | Every operation and event descriptor, and the envelopes around them (bootstrap, SSE, AG-UI, Device-call answers, the legacy WebSocket frame and errors), with payload types over shared definitions. |
| `json-schema.json` | One JSON Schema (2020-12) bundle: each operation's payloads, error codes, capabilities and retry semantics, and each event's payload. |
| `openapi.json` | OpenAPI 3.1 for the HTTP gateway of [ADR 0053](../adr/0053-http-gateway.md): queries and commands are `POST /operations/{name}`, views, events and Device calls share `GET /events`; Device-call answers use `POST /device-calls/{id}` and Session runs use the AG-UI route. Bootstrap uses `POST /auth/device` and `GET /catalog`. Security roles are the required capabilities. |
| `mcp-tools.json` | MCP tool definitions for every query and command. The MCP gateway serves an Agent's tools today, so this is the catalog's tool surface, not what the gateway advertises. |
| `released/catalog.json` | The last release's catalog, the baseline of the compatibility check. |

## Regenerating

After changing a protocol type or operation, run:

```sh
./gradlew :protocol:generateSchemas
```

and commit `protocol/schema/`. `./gradlew :protocol:checkSchemas` fails when the committed files differ from the catalog or when the catalog breaks the baseline. `:protocol:jvmTest` depends on it, so CI runs it with the JVM tests.

When cutting a release, record the baseline with `./gradlew :protocol:generateSchemas -PreleaseSchemas`. Bumping the HTTP `CatalogVersion.Current` resets the baseline on the next generation. A legacy WebSocket `ProtocolVersion.Current` bump preserves the HTTP baseline.

## What the check enforces

Within the same HTTP catalog major version, a change against the baseline may only add:

- operations and events;
- optional fields, or nullable ones, which read as null when absent;
- enum values, where every use of the enum is an optional or nullable object field (readers fall back to the default or null) or a `KnownEnumSet` (readers drop unknown values);
- union variants, where readers have an unknown fallback (for example `SessionEntry.Unknown`); the JSON Schema accepts unknown tags there.

Anything else breaks: removing or renaming an operation, event, field, enum value or variant; changing a type or kind; adding a required field or making one required; requiring another capability; removing an error code; changing `since` or retry semantics; removing a union's unknown fallback or a list's unknown-value tolerance. Types compare by shape, not Kotlin name, so renaming a class without changing its wire form passes.

The envelopes are compared like payloads. An enum in a list, a map or a nullable list element is intolerant: unknown values coerce only at object fields. The check ignores direction, so an addition that only appears in params is still treated as one old readers must decode.

A break needs the HTTP catalog major version bump (a `!` commit). Removals are deprecated for one release first.
