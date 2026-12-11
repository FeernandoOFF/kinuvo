---
title: "HTTP gateway"
description: "One HTTP gateway mapped from the catalog: request/response operations, one SSE stream per SDK instance with per-view revisions, bound Device calls, resource-scoped auth, AG-UI for outside clients and grant-scoped Remote execution."
---

Status: Proposed

Refines the gateway and client parts of [ADR 0050](0050-target-architecture.md). Operations and the invocation contract come from [0051](0051-kernel-and-operation-catalog.md). Views read projections and the token records of [0052](0052-storage-on-room.md). Run events keep the shapes of [archived ADR 0042](archive/0042-ag-ui-run-events.md).

## Context

Clients speak one WebSocket. It carries requests, responses, events with one global sequence, Device calls matched by id, ordered voice requests and screen frames. Tokens have one management flag. Execution grants see only the Sessions they created. `harness/remote` polls snapshots: `send` returns nothing, and a window of recent history can miss commits.

## Decision

`gateways/http` maps the catalog through `protocol/runtime` and contains no per-operation code.

**Request/response.** Queries and commands are POSTs, and errors carry the `WireError` code with a matching HTTP status. Command retries follow each command's declared semantics. A keyed command stores the caller's idempotency key with a fingerprint of the request and the durable result for a retention window. The same key with a different request is `conflict`.

**Event stream.** Each active SDK instance, authenticated as a Device, holds one SSE stream.

- The stream has its own transport sequence, used only to replay a dropped connection from a short buffer.
- Each view keeps an independent revision. A snapshot and the live deltas after it attach at one cutoff, and every delta names the revision it applies to.
- A client applies a delta only on top of that revision. A gap, or a change of view epoch (restart, rebuild, discard), resets the view with a fresh snapshot.
- Run events are fenced by run id and event index, and events for any other run are dropped.
- Kinuvo additions that are neither view state nor run events are `CUSTOM` events with `kinuvo:` names.

**Presence.** *Connected* (a stream is open), *foreground* (the app reports it) and *watching* (a visible view of that Session is subscribed) are separate. Notifications and foreground-only hosts use the right one.

**Device calls.** Each Device elects one receiving stream, and the Server sends Device calls only there. An answer binds the target Device, the stream generation, the pending call id and the deadline, and only the first completion is accepted. A lost answer is an uncertain outcome. The call is retried only if the tool is repeatable or the Device deduplicates by call id.

**Ordered operations.** Operations the catalog marks ordered, such as Live voice start, peer, pause, resume and end, are serialized per Device, and cancellation keeps today's semantics. Screen watch, frames and acknowledgements are ported with their flow control.

**Auth.**

- Credentials are the capability-scoped tokens of 0052. The web app uses a session cookie plus a required client header.
- Origin checks and trusted-proxy rules carry over unchanged.
- Each subscription, history read, screen frame stream and Device call is authorised for its resource when it opens. Streams are re-authorised or closed when their token is revoked, expires, is rotated or changes scope.
- An Execution grant reaches only its granted Agents and the Sessions it created. Creation records that ownership.
- A plugin operation is authorised against the intersection of the caller's scope, the installation's approved grants and the invocation scope (0054). Declaring an operation confers nothing.

**AG-UI for outside clients.**

- A run endpoint accepts AG-UI input. The thread id must match the route's Session.
- A client-supplied run id is adopted if unused, otherwise the Server mints one and reports it in `RUN_STARTED`.
- Only one new user message is admitted. History, client tools and state are ignored.
- `resume` goes through interrupt settlement, exactly like an answer from a Kinuvo client.
- Queue and Steer end the response with a `kinuvo:queued` or `kinuvo:steered` event, naming the queued message or the run it joined.

**Remote execution.** Grant-scoped operations replace polling: discover Agents, create a Session, send, cancel and answer. Send returns an admission receipt (run id or queued id) and is idempotent by submission id. Committed entries carry their run id, and the Remote harness follows the Session view instead of a history window. This is a transport change. Packaging Remote as a plugin follows later ([0055](0055-harness-policy-and-models.md)).

## Consequences

Screens subscribe to one view instead of re-fetching. Stock HTTP and AG-UI clients can reach a Server. Clients and Servers switch together, and old apps stop connecting, as 0050 accepts.

## Migration

1. **Prerequisite.** The ownership and token model (0052 step 4).
2. **Proof.** Serve one command and one view end to end through the new SDK path, with resume and resets tested.
3. **Request/response.** All queries and commands, with keyed retries.
4. **Event stream.** All views, Device calls with election and binding, presence, ordered voice, and screens.
5. **AG-UI endpoint.**
6. **SDK cutover.** The client, apps, CLI and `acp-agent` switch over (`!`).
7. **Remote.** Grant-scoped operations and the Remote harness on them. Delete the polling call.
8. **WebSocket removal.** Delete the WebSocket transport only after Device registration, foreground and watching, voice ordering and cancellation, and screen watch and acknowledgement are ported and covered by tests.
