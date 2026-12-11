---
title: "HTTP gateway"
description: "One HTTP gateway mapped from the catalog: request/response operations, one SSE stream per SDK instance with per-view revisions, bound Device calls, resource-scoped auth, AG-UI for outside clients and grant-scoped Remote execution."
---

Status: Proposed

Refines the gateway and client parts of [ADR 0050](0050-target-architecture.md). Operations and the invocation contract come from [0051](0051-kernel-and-operation-catalog.md). Views read projections and the token records of [0052](0052-storage-on-room.md). Run events keep the shapes of [archived ADR 0042](archive/0042-ag-ui-run-events.md).

## Context

One WebSocket carries requests, events with a global sequence, Device calls, ordered voice requests and screen frames. Tokens have one management flag. `harness/remote` polls snapshots: `send` returns nothing, and its history window can miss commits.

## Decision

`gateways/http` maps the catalog through `protocol/runtime` and contains no per-operation code.

**Catalog and negotiation.** On connect a client fetches the catalog: its version, the operations this Server serves (plugins included) and the capabilities available to the caller. Majors must match; within a major the client hides what the Server lacks.

**Request/response.** Queries and commands are POSTs; errors carry the `WireError` code and a matching status. Command retries follow each command's declared semantics. A keyed command stores the caller's key, a request fingerprint and the durable result for a retention window; the same key with a different request is `conflict`.

**Event stream.** Each active SDK instance holds one SSE stream, authenticated as a Device or, for Remote execution, under an Execution grant.

- The stream has its own transport sequence, used only to replay a dropped connection from a short buffer.
- Each view keeps an independent revision. A snapshot and the live deltas after it attach at one cutoff, and every delta names the revision it applies to.
- A client applies a delta only on top of that revision. A gap, or a change of view epoch (restart, rebuild, discard), resets the view with a fresh snapshot, which carries its Session log position; the client then catches up missed run commits from its last applied position, through any number of resets.
- Run events are fenced by run id and event index, and events for any other run are dropped.
- Other Kinuvo additions are `CUSTOM` events with `kinuvo:` names.

**Presence.** *Connected* (a stream is open), *foreground* (the app reports it) and *watching* (a visible view of that Session) are separate signals.

**Device calls.** Each Device elects one receiving stream, and the Server sends Device calls only there. An answer binds the target Device, the stream generation, the pending call id and the deadline, and only the first completion is accepted. A lost answer is an uncertain outcome. The call is retried only if the tool is repeatable or the Device deduplicates by call id.

**Ordered operations.** Operations marked ordered (Live voice start, peer, pause, resume, end) are serialized per Device, keeping today's cancellation. Screen watch, frames and acknowledgements keep their flow control.

**Auth.**

- Credentials are the capability-scoped tokens of 0052. The web app uses a session cookie plus a required client header.
- Origin checks and trusted-proxy rules carry over unchanged.
- Each subscription, history read, screen frame stream and Device call is authorised for its resource on open, resume and replay. Streams are re-authorised or closed when their credential is revoked, expires, is rotated or changes scope.
- An Execution grant reaches only its granted Agents and the Sessions it created; creation records that ownership.
- A plugin operation is authorised against the intersection of the caller's scope, the installation's approved grants and the invocation scope (0054). Declaring an operation confers nothing.

**AG-UI for outside clients.**

- A run endpoint accepts AG-UI input; the thread id must match the route's Session. A client run id is adopted if unused, otherwise the Server mints one and reports it in `RUN_STARTED`.
- Only one new user message is admitted; history, client tools and state are ignored. `resume` goes through interrupt settlement like a Kinuvo answer.
- Queue and Steer answer a stock client with a complete, contentless `RUN_STARTED`/`RUN_FINISHED`. Kinuvo's queued and steered acknowledgements stay on the extension path.
- The path is validated against the pinned AG-UI schema and a stock client.

**Remote execution.** Grant-scoped operations replace polling: discover Agents, create a Session, send, cancel and answer. Send is idempotent by submission id and returns an admission receipt, committed with admission. A queued receipt is durably linked to the run that later consumes it. Committed entries carry their run id, and the Remote harness follows the Session view. Packaging Remote as a plugin follows ([0055](0055-harness-policy-and-models.md)).

## Consequences

Screens subscribe to views instead of re-fetching. Stock HTTP and AG-UI clients can reach a Server. Old apps stop connecting, as 0050 accepts.

## Migration

1. **Prerequisite.** The ownership and token model (0052 step 4).
2. **Proof.** One command and one view end to end through the new SDK, with resume and resets tested.
3. **Request/response.** All queries and commands, with keyed retries.
4. **Event stream.** All views, Device calls with election and binding, presence, ordered voice, and screens.
5. **AG-UI endpoint.**
6. **SDK cutover.** The client, apps, CLI and `acp-agent` switch over (`!`).
7. **Remote.** Grant-scoped operations and the Remote harness on them. Delete the polling call.
8. **WebSocket removal.** Only after Device registration, presence, voice ordering and cancellation, and screen watch and acknowledgement are ported and tested.
