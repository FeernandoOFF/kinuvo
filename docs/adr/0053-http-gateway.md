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

## Proof decisions

- `protocol/runtime` holds the contract (`OperationRuntime`: `capabilities`, `invoke`, `open`, `awaitInvalid`, with an opaque `Credential`) and the stream's wire values. `server/core` binds it to the route table (`KernelRuntime`) until `server/host` exists, so the route table stays the one authorisation point; a view route declares its capabilities like any operation, and a WebSocket request for it is refused.
- The proof pair is `session.create` and the new `sessions.view` (an Agent's chats: a `SessionPage` snapshot, then `SessionPageChange` lists folded with `SessionPage.apply`). Creating a Session is a command every Device makes, and it shows up as a delta on the view, so one command drives the view end to end. `session.configure` covers the missing-capability refusal.
- Paths follow the generated OpenAPI: `POST /operations/{name}` and `GET /events`. `unauthenticated` joins the `WireError` codes; the statuses are `invalid_params` 400, `unauthenticated` 401, `forbidden` 403, `not_found` 404, `conflict` and `protocol_mismatch` 409, `unavailable` 503, anything else 500.
- Views attach through the `views` query parameter (a JSON array of id, operation and params) on each connection, so a reconnect can add or drop views. Events are `kinuvo:stream` (stream id, epoch, resumed; no id), `kinuvo:snapshot`, `kinuvo:delta`, `kinuvo:viewFailed` and `kinuvo:closed`. An event id is `<stream>:<sequence>`.
- A stream keeps its last 256 events and lives 60 seconds after its connection drops. A `Last-Event-ID` the buffer covers replays the gap; an unknown stream (a Server restart), another credential or a gap the buffer no longer covers opens a new stream, and every view starts over with a snapshot. A view's delta is the `diff` between its last two snapshots, read after a conflated change signal, so changes made while a snapshot is read are never lost or applied twice, and page metadata (favorites, aggregates, a Session leaving the chats) stays exact. A stream whose send queue overflows drops its connection and expires like any detached stream.
- A snapshot is the reset shape: it replaces the view at its revision. The SDK (`HttpTransport`) applies a delta only on its base revision and epoch; otherwise it drops the stream position and reconnects, which resets every view.
- A stream re-checks its credential on every Devices or tokens change and every validation interval, and ends every connection once it is revoked, rotated, expired or changes capabilities: replay and queued events stop, and an idle writer sends `kinuvo:closed` (`unauthenticated`); a client that takes none of the last writes for a second has its response aborted instead.
- The JVM Server mounts it beside the WebSocket only with `KINUVO_HTTP_GATEWAY=1`, behind the listener's origin and trusted-proxy rules. Bearer tokens only; the web app's cookie and client header, keyed retries, the run inbox's per-connection operations (subscriptions, presence, Device tools, voice, screens) and a Device id for gateway callers come with the later steps (presence and the Device id since landed, see *Event stream decisions*).
- The gateway's tests use loopback sockets (`@RealTime`): Ktor's test engine hands its client a response only once the response completes.

## Request/response decisions

- Every catalog query and command was already served by `KernelRuntime`/`routes.dispatch`, the proof's single dispatch point: `gateways/http`'s `POST /operations/{name}` dispatches any operation name generically, with no per-operation code to add. Step 3 is mainly proving that and adding keyed retries. A `CatalogReachabilityTest` sweeps the whole catalog over a real Server, posting every declared query and command and asserting none answers `Unknown method`, and that a Device-only credential is refused `forbidden` wherever an operation declares `Management`. The sweep sends each operation's minimal declared params and counts an operation reachable only on a result, a typed error it declares, or `invalid_params` from validation; an `internal` failure or `Unknown method` fails it. Operations that need connection state aren't served yet and are excluded explicitly (`NotServedYet` in the test), each listed under step 4 below.
- A keyed command's idempotency key travels on the `Idempotency-Key` request header (`IdempotencyKeyHeader`, `protocol/runtime`); a request without one is `invalid_params`. `gateways/http`'s `KeyedRetries` reserves the key atomically on first arrival (one `Mutex`-guarded `getOrPut`), holding the reservation's body fingerprint and a `CompletableDeferred` outcome: a concurrent or later request for the same (operation, credential, key) with a matching fingerprint awaits that same outcome instead of invoking the operation again, so a command runs exactly once no matter how many callers race on the same key; a different fingerprint is `conflict`, answered immediately without waiting on the in-flight call.
- An outcome is cached and replayed only once it's a result worth replaying: an `Outcome.Ok`, or a `Failed` with a declared, non-`Internal` code. A `WireErrorCode.Internal` failure, or the compute throwing (most commonly the original caller's connection dropping and its coroutine being cancelled), is an uncertain outcome under ADR 0051's Keyed semantics, so the reservation is released instead of stored, and the next request for that key re-executes the command. A concurrent waiter on a reservation released this way is completed with a synthetic, retryable `Internal` failure rather than the original caller's own cancellation, so one caller disconnecting can't silently fail an unrelated caller's request.
- Every keyed request is authenticated and checked against the operation's declared capabilities before the store is consulted, so a revoked or expired credential never replays a stored outcome. Expiry is lazy: a slot carries its settle time and is dropped against an injected clock on access or insert, with no per-entry task, and settlement and cleanup run under `NonCancellable` so a cancelled owner always frees its key and completes its waiters.
- Keys are held in memory only, bounded by count and by a retention window (`RetryLimits`, default 10,000 keys for 24 hours), not in Room: no catalog command declares `Retry.Keyed` yet, so there is no durable-storage requirement to design against. Eviction only ever drops the oldest *settled* entry; an in-flight reservation is never evicted, so the map can briefly exceed its capacity rather than break a caller waiting on one. The mechanism is proven against a synthetic command descriptor in `gateways/http`'s tests, including a latch-gated test asserting two concurrent same-key requests invoke the command once and both observe the same result.
- `execution.resume` and `execution.exposure.grant` stay `Retry.Never`, not reclassified to `Retry.Keyed`: neither handler is idempotent or atomic. `ExecutionCoordinator.resume` fails outright with `CannotResume` on a second call once a Session is no longer `lost`, and its recovery is a multi-step sequence (discard, seal, append a fresh-id Notice, then a separate mutate with a new random `generation`) with no single transaction wrapping it, so replaying a cached success after a partial crash would be unsafe. `RemoteLinks.grant` (via `ExecutionService.grant`) mints a new random token on every call and silently invalidates the prior grant, with no "already granted" check, and the outer service does a non-atomic grant-then-forget-invite sequence across two stores. Both fail the "safe to replay by key" bar, so they're left as-is.
- `client/sdk`'s `HttpTransport.call` never retries automatically, for any retry kind, so `Retry.Never` commands are already never auto-resent; nothing changed there. Generating an idempotency key and deciding when to retry a `Retry.Keyed` command is left to the caller for now.

## Event stream decisions

- Views are generic: `routes.open` serves any catalog `View` by name, so every catalog view (today only `sessions.view`) attaches to the stream with no per-view code. `CatalogReachabilityTest` opens every declared view on one stream and fails on anything but a snapshot, a declared error or `invalid_params`, and checks a Device-only caller is refused `forbidden` where a view declares `Management`.
- Event families travel on the same stream. A connection names the families it wants in the `events` query parameter (a JSON array of event names, at most 64); each arrives as `kinuvo:event` carrying a `ServerEvent` (name, payload), at the stream's transport sequence, so it is buffered and replayed like a view event. Names the Server lacks are ignored, and a Management-only family (execution catalog, screens, browser, computers) reaches only a Management credential, as on the WebSocket. Events carry no revision, so they have no reset of their own: a connection that names another set of families starts a new stream, and a stream that didn't resume tells the client it may have missed events and should re-read what they announce. Session updates, run events included, are not a family: they follow `session.subscribe` (below).
- A family's listener is open before `kinuvo:stream` is written, so nothing after the opening is missed. Its queue is bounded (256): a listener that falls behind fails rather than skipping events, and the stream closes, so the client's next connection starts a new stream.
- A gateway caller is the Device its token belongs to (`PeerRegistry.deviceOf`). `device.tools`, `device.push`, `device.rotateToken`, `client.presence`, `surfaces.catalogs`, `devices.list` and `devices.revoke` are served over HTTP. `device.tools` records the Device's tools, and with a stream header also elects that stream (below). Rotation answers the replacement and ends every stream of the old credential (`kinuvo:closed`, `unauthenticated`); revocation ends the revoked Device's WebSocket connections and gateway streams.
- Presence is held per SDK instance, that is per stream. An instance is *connected* while its stream has a connection attached (`OperationRuntime.attach`); it is *foreground* as its own `client.presence` reports say, true until one says otherwise as on the WebSocket; and it watches a Session only in the foreground. A Device watches while any of its instances does, so one backgrounded instance can't stop runs another is watching. A `client.presence` or `surfaces.catalogs` call names its instance with the `Kinuvo-Stream` header (`StreamEvents.StreamHeader`) and is `invalid_params` without a connected one, so the client sends them after each `kinuvo:stream`. Detaching drops the instance's presence and Surface catalogs, and so does its credential going invalid, which the Server checks on every Devices or tokens change. Attaching is cancellation-safe: an attach cancelled midway leaves nothing connected. `devices.list` counts a Device connected over either transport, and a foreground-only Server counts gateway watchers before stopping unwatched runs.

- `session.subscribe` over HTTP binds to the caller's stream, named by the `Kinuvo-Stream` header (`invalid_params` without one), and lasts as long as the stream, through dropped connections. Updates arrive as `kinuvo:event` named `session.update`, filtered for the caller as on the WebSocket (`SessionUpdate.forCaller`: no Agent-wait preview body without `Management`), so they buffer and replay like the rest of the stream. A new stream starts with no subscriptions; the client subscribes again with `after` set to its last applied entry, and the catch-up `Snapshot` or `Continued` brings it level, through any number of resets.
- Device calls: a stream that posts `device.tools` with its header becomes that Device's *elected* stream, at a new generation, and is registered as the Device's receiver for Device tools and Computer actions, replacing any WebSocket or other stream. Its activity follows its presence. Each call goes out on that stream as `kinuvo:deviceCall` (`DeviceCall`: id, operation, generation, deadline, params), and the Device answers with `POST /device-calls/{id}` (`DeviceCallAnswer`). An answer is accepted only from the stream the call went to, for its generation while that generation still holds the election, before its deadline, and only once; otherwise `forbidden`, `conflict` or, once the call is no longer pending, `not_found`. A call is sent only while its stream is attached and holds the election at the call's generation. It fails when its deadline passes (60 seconds), when the stream detaches or ends, or at once when any stream, its own included, declares the Device's tools again; a resumed connection never replays a Device call, since it may have failed while the connection was down; a cancelled call stops waiting and its answer is refused. A failed or lost call is an uncertain outcome to the caller; `DeviceTools` keeps today's behaviour, treating it as an unavailable Device and asking the user, with no automatic resend. A stream's election ends with its connection, so a client re-posts `device.tools` after each `kinuvo:stream`.
- Voice: a live call (`voice.call.start`) binds to the caller's stream, named by its `Kinuvo-Stream` header (`invalid_params` without one), one call per stream. Its `voice.call.update` events go out on that stream as `kinuvo:event` whatever families it named, and buffer and replay like the rest; the call ends with the stream, not with a dropped connection. Peer, pause, resume and end act only on that stream's call, ignoring another call's id as on the WebSocket. The operations the route table marks ordered run one at a time per Device (per credential without one), in arrival order. `voice.transcribe` and `voice.synthesize` sent with a stream and a `Kinuvo-Request` header (the caller's own id for the request) can be stopped by `voice.cancel` naming that id from the same stream; the cancelled request answers `conflict`, a second running request with the same id is refused with `conflict`, and `voice.cancel` answers success whether or not anything was running, as on the WebSocket.

## Consequences

Screens subscribe to views instead of re-fetching. Stock HTTP and AG-UI clients can reach a Server. Old apps stop connecting, as 0050 accepts.

## Migration

1. **Prerequisite.** The ownership and token model (0052 step 4).
2. **Proof** (done). One command and one view end to end through the new SDK, with resume and resets tested.
3. **Request/response.** All queries and commands, with keyed retries.
4. **Event stream.** All views, Device calls with election and binding, presence, ordered voice, and screens.
   Done so far: every view and the Server's event families on the stream, with resume and reset; a Device identity for gateway callers; presence; Session subscriptions with run events; Device calls with election and binding; ordered voice with `voice.cancel`. See *Event stream decisions*.
   Remaining: screens (watch, frames and acknowledgement).
   Operations the sweep still excludes, because they need per-connection state (a gateway caller answers them with an `internal` failure):
   - `screens.open`, `screens.list`, `screens.watch`, `screens.unwatch`, `screens.ack`, `screens.control`, `screens.input`, `screens.command`: screen watch and acknowledgement state is bound to one connection.
5. **AG-UI endpoint.**
6. **SDK cutover.** The client, apps, CLI and `acp-agent` switch over (`!`).
7. **Remote.** Grant-scoped operations and the Remote harness on them. Delete the polling call.
8. **WebSocket removal.** Only after Device registration, presence, voice ordering and cancellation, and screen watch and acknowledgement are ported and tested.
