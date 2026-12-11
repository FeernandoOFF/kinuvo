---
title: "HTTP gateway"
description: "One HTTP gateway generated from the catalog: request/response operations as POST, one multiplexed SSE stream per Device carrying view snapshots and deltas, AG-UI runs and Server-to-Device calls answered by POST, capability-scoped tokens, resume by Last-Event-ID, and the WebSocket RPC removed."
---

Status: Proposed

Refines the gateway and client parts of [ADR 0050](0050-target-architecture.md). Operations and their kinds come from [0051](0051-kernel-and-operation-catalog.md), views from the projections of [0052](0052-storage-on-room.md). The Remote harness over this gateway is in [0055](0055-harness-policy-and-models.md). The run event shapes of archived ADR 0042 stay.

## Context

Every client speaks `Frame` over one WebSocket (`/ws`): requests, responses, events with a global `seq`, and Server-to-Device requests (`device.read`, `computer.act`) matched by id. The handshake negotiates `ProtocolVersion` 9. A Session subscription sends a `SessionSnapshot` and then `SessionChange` frames; other screens re-fetch on `*.changed` events. AG-UI events travel inside the subscription. `CUSTOM` is modelled but never sent, and `STATE_*` events do not exist. `harness/remote` polls `execution.remote.call` every 200 ms. Device tokens carry one `management` flag.

## Decision

`gateways/http` is a KMP ktor-server module that maps the catalog through `Dispatch` and contains no per-operation code. Every path is under `/v1` (the catalog major).

**Catalog and negotiation.** `GET /v1/catalog` returns the `CatalogVersion`, the operations this Server serves (plugins included) and the capabilities of the caller's token. A client sends the minor it was built against in `Kinuvo-Catalog`. The Server refuses with `protocol_mismatch` only across majors. Within a major, the client hides what the Server lacks.

**Request/response.** `query` and `command` operations are `POST /v1/ops/<group>.<name>` with the params as the body. The response is the result, or `{code, message, data}` with status 400, 403, 404, 409, 503 or 500 by code. Bodies are JSON, or CBOR when `Content-Type: application/cbor`, which suits audio and attachments. Commands take an `Idempotency-Key`, which becomes the submission id that admission already dedupes.

**One event stream per Device.** `GET /v1/events` opens an SSE stream and returns its id in the first event. Subscriptions are operations on that stream: `POST /v1/events/<stream>/subscribe {view, params, after?}` and `…/unsubscribe`. Every event names its subscription in `metadata.kinuvo.sub`.

- **Views** (`view` operations: the inbox, a Session, Agents, Devices, a plugin's Board). A view sends `STATE_SNAPSHOT` with its state and cursor, then `STATE_DELTA` events whose `delta` is JSON Patch. View state is a projection: the Server owns it, and clients only apply patches and cache. A Session view holds a window of recent entries, and older entries come from the `sessions.history` query.
- **Runs.** While a Session view is subscribed, the active run's AG-UI events (`RUN_STARTED` through `RUN_FINISHED`/`RUN_ERROR`, interrupts included) are interleaved on the stream under that subscription, unchanged from ADR 0042. A committed entry reaches the view as a delta.
- **Kinuvo extensions** that are neither state nor run events are `CUSTOM` with `kinuvo:` names: `kinuvo:device_call`, `kinuvo:notice`, `kinuvo:screen_status`.
- **Server-to-Device calls** (`deviceCall` operations) arrive as `CUSTOM kinuvo:device_call {callId, op, params, deadline}`. The Device answers with `POST /v1/device-calls/<callId>` carrying the result or an error. With no stream open or past the deadline, the call fails `unavailable`. An open stream is the Device's presence. Keepalive comments go out every 15 s.

One multiplexed stream keeps a browser under HTTP/1.1's six-connection limit and gives each Device one presence. Screen frames are binary and frequent, so they use their own `GET /v1/screens/<id>/frames` (`multipart/x-mixed-replace`, JPEG parts), and acknowledgements stay an operation.

**AG-UI for outside clients.** `POST /v1/agents/<agent>/sessions/<session>/runs` accepts AG-UI `RunAgentInput` and answers with that run's event stream, so stock AG-UI clients work. The Server owns history: it takes only messages whose ids the log doesn't have, `forwardedProps.kinuvo.mode` picks Turn, Queue or Steer, and client `tools` and `state` are ignored. Kinuvo clients send with `sessions.send` and watch the Session view instead.

**Auth.**

- Each Device pairs with `POST /v1/pair {pairingCode, device}` and gets a bearer token. The token is stored hashed and is scoped to a user, a Device and a capability set derived from the user's role and the owner's choice at pairing. It lasts 90 days and is rotated with `POST /v1/auth/rotate`.
- The web app keeps the `__Host-kinuvo-session` cookie, and every non-GET request must carry the `Kinuvo-Client` header.
- Harness bindings, plugins (0054) and Execution grants get short-lived tokens scoped to their Session, binding or granted Agents.
- Authorisation is the one check in `Dispatch`, and the per-Device limit on concurrent requests carries over.

**Reconnect and resume.**

- Every event carries an SSE `id`: `<sub>:<cursor>`. A view's cursor is its source `gseq`, or a version counter for views not built from the log. A run event's cursor is its index in the run.
- A client that reconnects sends `Last-Event-ID` and re-subscribes with `after`. If the gap is still in the view's in-memory delta ring, the Server replays the deltas. Otherwise it sends a fresh `STATE_SNAPSHOT`.
- An active run replays from `RUN_STARTED`, as catch-up does today.
- Device calls aren't replayed. A call lost with its stream fails, and the Server retries it when the tool allows.
- The SDK keeps its exponential, jittered `Schedule` between attempts.

## Consequences

- Clients stop re-fetching on `*.changed`. Each screen subscribes to one view and caches the snapshot it patches.
- Any HTTP client, `curl` included, and any AG-UI client can reach a Server, and the OpenAPI document describes it.
- All clients and Servers move to the new transport together. Old apps stop connecting, as 0050 accepts.
- Tailcat and the embedded Server carry HTTP as they carry the WebSocket today.

## Migration

1. **Request/response.** Add `gateways/http` with `/v1/catalog` and all `query`/`command` operations, on the existing listener beside `/ws`. Add pairing, rotation and the capability-scoped tokens. Contract tests call every operation over it.
2. **Event stream and views.** Add the event stream, the inbox and Session views with snapshot, delta and resume, Device calls, and screen frames. Validate run events against AG-UI `schema.json` over HTTP.
3. **AG-UI runs endpoint** for outside clients.
4. **Clients.** Re-implement `KinuvoClient` over HTTP and SSE, keeping its `call`/`request` shape. Switch `ConnectedServer`, the apps, the CLI and `acp-agent`, and run the UI e2e flows and `TestServer` over the gateway. This is a `!` commit.
5. **Remote harness.** Move `harness/remote` to the runs endpoint and the Session view, and delete `execution.remote.call` and its polling.
6. **WebSocket removal.** Delete `/ws`, `Frame`, `FrameConnection`, `ServerRuntime`'s connection handling, `ProtocolVersion` and `MAX_CONCURRENT_REQUESTS`'s WebSocket enforcement.
