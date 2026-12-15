---
title: "Plugin host"
description: "Plugins contribute through a per-installation manifest and reach the kernel only through ports, over one message ABI shared by in-process Kotlin and WASM, with grants enforced on every call and features moved in gated slices."
---

Status: Proposed

Refines the plugin part of [ADR 0050](0050-target-architecture.md), replacing archived ADR 0011's format 1. See [0051](0051-kernel-and-operation-catalog.md) for descriptors, [0052](0052-storage-on-room.md) for storage and durable delivery, [0053](0053-http-gateway.md) for authorisation, [0055](0055-harness-policy-and-models.md) for model and harness contributions.

## Context

`ServerPlugin` contributes through typed properties, including confined files, attachment staging, Browser, Live voice and per-Agent teardown. Hosts construct plugins in code, and native code can bypass format 1's grants. There are no triggers, UI contributions, event subscriptions or WASM.

## Decision

**Contributions.** Tools with declared Risk, operations (descriptors, named after the plugin), model providers, harness adapters, triggers, a settings schema, and UI surfaces.

A configurable provider the Server picks in its own settings (web search, notifications and similar services) is contributed as `Contribution.Service(kind, id, name)`. It is not a catalog operation: clients reach it only through the kernel's own operations for that kind (for example the service settings and test operations), which send it plugin messages.

**Ports** are the only way into the kernel: Sessions (submit, create), log reads in scope, own storage, named secrets, allow-listed HTTP, events, `Models`, timers, confined files, attachment staging, and Browser and Live voice access. The lifecycle covers activation, per-Agent release and shutdown. Each exists before the callers that need it move.

**Installations.** A manifest declares:

- network hosts and secrets;
- Session scope;
- the highest tool Risk and the tool categories;
- events;
- UI surfaces;
- operations and their capabilities;
- tables and quota.

An admin approves it for one installation instance. Schema, quota and grants are bound to that instance. A port call is allowed only within the intersection of the caller's scope, the instance's approved grants and the invocation's scope. Declaring something confers nothing. Refusals are logged.

**Message ABI.**

- A plugin exports `handle` and imports `call`. Each takes one envelope (`id`, `kind`, `target`, payload) and returns one.
- For WASM, bytes cross through the guest's linear memory. The guest exports allocate and free, owns its buffers, and is told the maximum message size. The host bounds-checks every pointer and length and copies out before freeing.
- The encoding profile is deterministic CBOR with serial names and a `type` discriminator. Shared fixtures that a Kotlin and a non-Kotlin guest both round-trip define it.
- Types whose serializers are JSON-only, such as `SessionEntry.Unknown`, cross as embedded JSON text.
- In-process Kotlin plugins pass the same envelope types unencoded; a test mode forces CBOR.

**Calls and time.**

- Bounded host calls are synchronous for the guest: storage, secrets, and log reads with limits.
- Slow calls (submit, HTTP, `Models`) return a pending handle at once. The result arrives later as a `handle` message.
- Cancelling a pending call is its own message, distinct from exhausting fuel or memory. Every pending call settles exactly once: done, failed, cancelled, or uncertain when the host can't know whether the effect happened.
- No guest callback ever runs inside the database writer transaction.
- Durable events follow 0052: the event is handled outside the transaction, storage writes are staged, and side-effecting calls (submit, HTTP, `Models`) become outbox entries instead of being issued. All commit with the cursor, discard and grant checks. Deliveries carry a stable key, and poison events are parked.

**Streaming contributions.** Model providers and harness adapters stream. They use a separate bounded streaming contract with backpressure, cancellation and an end marker, not request and response envelopes.

**Tiers.**

- First-party Kotlin plugins run in process. They are trusted code, and the ports are their API, not a sandbox.
- Third parties ship WASM, run by Chasm, for contributions, or an MCP server for tools only.
- WASM activation requires enforced grants and a passing conformance suite on that host target. Chasm's Android floor is checked against Kinuvo's minimum SDK; below it, the tier is off.

**Settings and UI.**

- Settings schemas render natively in every client, and the plugin validates them field by field.
- A UI surface is an artifact bundle in the sandboxed web view. Its bridge is origin-checked and calls only the plugin's own operations, through the catalog, as the viewer.
- The viewer's credential stays in the host.

**Moving features.** The first slice is Board and Tasks, end to end: tables, import with its receipt, operations, a durable consumer and a UI surface. Later features each wait for the ports they need:

- Workflows wait for `sessions` and `timers`.
- Reflection waits for `Models`.
- Voice, Browser and Screens wait for their ports.
- Providers and harnesses wait for the streaming contract.

Routines become scheduled Workflows once those Workflows keep the schedule, Session continuity, the prior run's outcome, the Approval timeout and quiet reporting.

## Consequences

The kernel loses most feature code. WASM plugins run alike wherever Chasm runs. Every port call costs a grant check.

## Migration

1. **Format 2 and in-process tier.** Ports for what plugins use today, including confined files, attachments, Browser, Live voice and per-Agent release. Move today's plugins onto it a few per PR, and delete each `ServerPlugin` member after its last user moves.
   Still open from this step: the forced-CBOR test mode, and HTTP calls that return a pending handle, can be cancelled and settle with a terminal outcome.
2. **Grants and settings.** Installation instances, approval, intersection enforcement, the native settings renderer.
   First slice: installations live in `config.yaml` (configuration stays in files, per 0052), each with its settings and approved access, managed through the `plugin.*` operations. Ports refuse anything outside the manifest's access ∩ the approval ∩ the host's `PluginPolicy`. Ports read the effective access on every call, and again after resolving references. A service's settings save into its installation (`service/instance` provider IDs) and never approve anything: the settings screen lists what the provider will reach and an admin allows it with `plugin.approve` before testing or saving. Service options saved before this step move into approved installations once.
   Still open from this step: lifecycle messages per installation, a client screen for installations beyond service providers, and host policies that restrict anything.
3. **Storage and events.** The storage port (0052 step 7), durable and live events, `sessions`, `log`, `timers`.
4. **First slice.** Board and Tasks, end to end.
5. **Streaming contract.**
6. **WASM tier.** Chasm with the ABI fixtures and a conformance suite run against both tiers on each supported host target. This gates third-party installs.
7. **Further features.** As their gates open.
