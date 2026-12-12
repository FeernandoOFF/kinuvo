---
title: "Protocol schemas"
description: "How the committed protocol schemas are generated and what the compatibility check enforces."
---

The operation catalog (`protocol/src/operation/Catalog.kt`) generates the contract files in `protocol/schema/`. They are committed so that reviewers see every wire change as a diff.

| File | Contents |
|---|---|
| `catalog.json` | Every operation and event descriptor, with payload types over shared definitions. |
| `json-schema.json` | One JSON Schema (2020-12) bundle: each operation's payloads, error codes, capabilities and retry semantics, and each event's payload. |
| `openapi.json` | OpenAPI 3.1 for the HTTP gateway of [ADR 0053](../adr/0053-http-gateway.md): queries and commands are `POST /operations/{name}`, views and runs answer with SSE, `GET /events` is the event stream and Device calls are webhooks. Security roles are the required capabilities. |
| `mcp-tools.json` | MCP tool definitions for every query and command. The MCP gateway serves an Agent's tools today, so this is the catalog's tool surface, not what the gateway advertises. |
| `released/catalog.json` | The last release's catalog, the baseline of the compatibility check. |

## Regenerating

After changing a protocol type or operation, run:

```sh
./gradlew :protocol:generateSchemas
```

and commit `protocol/schema/`. `./gradlew :protocol:checkSchemas` fails when the committed files differ from the catalog or when the catalog breaks the baseline. `:protocol:jvmTest` depends on it, so CI runs it with the JVM tests.

When cutting a release, record the baseline with `./gradlew :protocol:generateSchemas -PreleaseSchemas`. Bumping `ProtocolVersion.Current` resets the baseline on the next generation.

## What the check enforces

Within one protocol version, a change against the baseline may only add:

- operations and events;
- optional fields, or nullable ones, which read as null when absent;
- enum values, where every use of the enum is an optional or nullable field (readers fall back to the default);
- union variants, where readers have an unknown fallback (for example `SessionEntry.Unknown`).

Anything else breaks: removing or renaming an operation, event, field, enum value or variant; changing a type or kind; adding a required field or making one required; requiring another capability; removing an error code; changing `since` or retry semantics. Types compare by shape, not Kotlin name, so renaming a class without changing its wire form passes.

A break needs a protocol version bump (a `!` commit). Removals are deprecated for one release first. Enums inside lists count as intolerant, even behind `KnownEnumSet`.
