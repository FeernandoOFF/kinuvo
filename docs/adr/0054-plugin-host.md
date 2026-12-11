---
title: "Plugin host"
description: "Plugins contribute through one manifest and reach the kernel only through ports, over a handle/call message ABI with CBOR catalog types shared by in-process Kotlin and WASM (Chasm); capability manifests are approved by an admin and enforced on every port call; Server features move out one at a time."
---

Status: Proposed

Refines the plugin part of [ADR 0050](0050-target-architecture.md) and replaces archived ADR 0011's manifest format 1 and `PluginHost` grants. Plugin operations join the catalog of [0051](0051-kernel-and-operation-catalog.md), plugin tables and cursors come from [0052](0052-storage-on-room.md), and plugin UI is served by [0053](0053-http-gateway.md). Model providers and harness adapters as contributions are in [0055](0055-harness-policy-and-models.md).

## Context

`ServerPlugin` is a Kotlin interface with about fifteen typed, nullable contribution properties (`taskProviders`, `browser`, `voice`, `mcp`...) plus `prepare(run)` for tools. Hosts construct plugins by hand in `jvmPlugins()` and `sharedPlugins()`. Manifest format 1 declares tools, providers, settings and access (network, files, secrets). `PluginHosts.bind` enforces that access for HTTP, files and bound values, but native code can bypass it. There are no triggers, no UI contributions, no event subscriptions and no WASM. Most features (Routines, Workflows, Board, Knowledge, Artifacts, Skills, Screens, Teams) are still inside `server/core`.

## Decision

**Contributions.** Manifest format 2 is a catalog type in `protocol`. A plugin contributes:

- tools, with their `ToolSpec` and declared Risk;
- operations, named `<plugin>.<name>` and declared with the 0051 DSL, views included;
- model providers and harness adapters (0055);
- triggers: a schedule, a log-entry filter, or an operation another system calls as a webhook;
- a settings schema;
- UI surfaces: a Side panel tab, a settings page or a Session card, each an artifact bundle.

**Ports.** A plugin reaches the kernel only through these ports:

| Port | Does |
|---|---|
| `sessions` | submit a Turn, Queue or report to a Session through its runner's admission; create a Session |
| `log` | read entries of Sessions in scope |
| `storage` | the plugin's own tables (0052) |
| `secrets` | read a named Secret reference the admin bound |
| `http` | fetch an allowed host; redirects off and size caps, as in ADR 0011 |
| `events` | durable subscriptions and the live bus |
| `models` | one-shot requests to the kernel `Models` service (0055) |
| `timers` | ask the kernel scheduler to wake the plugin |

**One message ABI.**

- A plugin exports `handle(bytes) -> bytes`, and the host gives it `call(bytes) -> bytes`. Both carry a CBOR envelope `{id, kind, target, payload}` whose payload is a catalog type encoded with kotlinx-serialization CBOR.
- The host sends invoke tool, invoke operation, deliver event, fire trigger and validate settings. The plugin sends port requests.
- `call` is synchronous from the plugin's side and has a deadline. Each plugin instance handles one message at a time.
- In-process Kotlin plugins use the same envelope types through `server/plugin-api`'s typed SDK, without encoding. A test mode forces a CBOR round trip, so a plugin behaves the same in both tiers.
- WASM plugins run in Chasm (`server/plugin-wasm`), which is pure Kotlin and so runs on JVM, Android and iOS hosts alike. They get fuel and memory limits.
- A Component Model binding can replace the byte envelope later without changing the payload types.

**Tiers and trust.**

- First-party plugins are Kotlin, in process. They are trusted code: the ports are their only API, but this is not a sandbox, as ADR 0011 already noted.
- Third parties ship WASM, or an MCP server for tools only.
- Hosts list plugins in one registry per host instead of constructing them in code. WASM plugins are installed from a file or URL by an admin.

**Capability manifest.** A manifest declares:

- network hosts;
- named secrets;
- Session scope: none, Sessions it created, listed Agents, or all;
- the highest Risk and the tool categories its tools may declare;
- the entry types and events it subscribes to;
- its UI surfaces;
- its operations and their `Capability` values;
- its storage tables and quota.

An admin approves the manifest at install and again when an update widens it. The host checks every port call against the approved manifest. A refusal returns `forbidden` to the plugin and logs it. First-party manifests are approved with the build and are enforced the same way.

**Events.**

- **Durable** subscriptions are rows with a cursor (0052). A delivery is a `deliver event` message: port writes made while handling it share its transaction, and the cursor advances only when `handle` returns success. Use them for anything that changes state.
- **Live** events go on an in-memory bus with no cursor and best-effort delivery. Use them for UI updates and telemetry.

**Settings.** `SettingsSchema` gains Secret reference, list and group fields beside Text, Url, Boolean, Integer and Choice. Every client renders it natively. The plugin validates a submitted value through `handle`, and errors are reported per field.

**Custom UI.** A UI surface is an HTML artifact bundle that the gateway serves from `/v1/plugins/<id>/ui/`. It runs in the same sandboxed web view as an HTML Surface, with no network access. A `postMessage` bridge lets it call only its plugin's own operations, with the viewer's token.

**Features become plugins**, in this order:

1. Board and Tasks; `TasksPlugin` is already plugin-shaped.
2. Artifacts, with their metadata in plugin tables and their content in files.
3. Knowledge; `KnowledgePlugin` is already plugin-shaped.
4. Skills.
5. Workflows, absorbing Routines as scheduled Workflows, with the Heartbeat as one of them.
6. Reflection, over the `models` port.
7. Voice and Live voice.
8. Browser and Screens.
9. Device tools.
10. Computer use (`cua`, the Android driver).
11. Model providers (0055).
12. Harness adapters other than the built-in one (0055).

Each move imports that feature's files into its tables and deletes the code from the kernel.

## Consequences

- The kernel loses most of `server/core` and its feature routes. Feature operations stay in the catalog under the plugin's name.
- A WASM plugin runs unchanged on phone and desktop Servers.
- Every port call costs a manifest check, and WASM calls also cost CBOR encoding.
- Chasm's interpreter is slower than a JIT. Heavy work stays in first-party Kotlin or in an MCP server.

## Migration

1. **Format 2 and the in-process tier.** Add manifest format 2, the envelope types and the in-process tier in the kernel, with ports for `secrets`, `http` and tools. Port the existing plugins (ntfy, Firecrawl, Todoist, CalDAV, Anytype, Executor, exec, MCP, the browser, the secret providers) a few per PR. Delete each `ServerPlugin` property as its last user moves, and delete format 1 with the last of them.
2. **Enforcement and approval.** Add capability enforcement and admin approval, plus the native settings renderer and per-field validation.
3. **Storage and events.** Add the `storage` port with plugin tables (0052 step 6), the `events` port with durable cursors and the live bus, and the `sessions`, `log` and `timers` ports.
4. **WASM tier.** Add `server/plugin-wasm` on Chasm and a sample plugin. One conformance suite runs the same plugin in both tiers.
5. **Plugin operations and UI.** Contributed operations join the runtime catalog, and plugin UI is served and bridged.
6. **Features.** Move each feature in the order above, one per PR series.
