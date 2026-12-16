# SDK transport checks

The app uses HTTP over the network and the direct runtime port for embedded Servers.
`KinuvoClient` creates its own HTTP transport unless a caller supplies a transport. Each HTTP instance owns its credential, catalog and stream. Run
`HttpTransport.run` once; its callbacks accept events by returning. Repositories
use `streamOpenings` to re-read family read models and subscribe again after a
fresh stream or reset. A resumed stream retains its subscriptions and positions.
`KinuvoClient.watch` exposes catalog views; release each `WatchedView` with `close`
when its owner leaves. The app keeps at most 32 fixed-window `sessions.view`
registrations, prioritizing the selected Agent and recently viewed Agents. Removed
Agents release their views; other lists and older pages use `sessions.list` queries.
The Server caps live windows at 200 Sessions and bounds encoded pages below the
native SSE frame limit, returning `hasMore` when a window is shortened. A summary
that alone exceeds the page budget carries shortened labels and omits settings;
`session.get` retains its full details. The app folds live pages with
`SessionPage.apply` and uses fixed-cutoff `session.historyRange` queries to recover commits older than the subscription window before applying
buffered live updates. Offline caches store only applied entries and their rewrite
marker, never active run events or stream credentials.

`DirectTransport` implements the same `SdkTransport` port over `OperationRuntime`
and `BootstrapRuntime`, running Server work on an injected dispatcher, with no
HTTP client or socket. Each opening attaches a fresh stream identity; changing views or event families,
backgrounding and reconnecting release its subscriptions before the next opening.
Views keep their own ids and revisions. Calls run once, and Device answers stay
bound to their opening and deadline. `dispose` waits for detach and subscription
cleanup. Keyed commands require the HTTP gateway's retry store; none are currently
declared in the catalog.

The embedded endpoint supplies a factory so each client gets its own instance.
The CLI's temporary Server starts its runtime and external-harness MCP listener
without starting an app-gateway listener. Bootstrap authenticates its temporary
token before attaching, giving both local commands and CLI Computer a Device id.
Embedded apps select the direct endpoint. Desktop and CLI join an already running
Server over its HTTP listener, using the same home and advertised credential.

Each opening republishes presence and Surface catalogs and elects tools only when
`registerDeviceTools` is enabled. Device callbacks run without blocking stream
events, stop at their deadline, and answer only their original opening. A dropped
answer has an uncertain outcome and is never executed again by the SDK.

Live voice controls queue before their POSTs; cancellation uses a separate POST
bound to the original request's stream and credential, even after a drop. The
Server remembers the last 256 cancelled request ids on each stream so a delayed
voice request cannot start after its cancellation arrives.

Screen and voice owners keep watches, acknowledgements and the live peer on a
resumed stream. A replacement stream makes the screen owner re-read, watch and
reclaim requested control, and makes the voice owner end the lost call. Starts
and input are never replayed. Acknowledging a replayed frame through the same
`ScreensClient` sends at most one successful acknowledgement.

Web clients exchange their cookie through `/auth/session`, discover `/catalog`,
and rotate through `/auth/rotate`. Native clients use `/auth/device` and bearer
rotation. `KinuvoClient.connect(retry)` applies to bootstrap and the first stream;
after connecting, the transport reconnects automatically. Only the transport's
lifecycle retries; individual HTTP requests remain single-attempt.

The app's lifecycle calls `setActive`. Background closes the foreground HTTP
stream; a background-scoped transport stays connected. Computer holds a
connection lease on the existing client and reports foreground and watching as
false while the app is hidden. Close releases the stream; `dispose` also waits
for its owner to finish. An injected HTTP client remains owned by its caller.

Run the common lifecycle cases on JVM or iOS:

```sh
./gradlew :client:sdk:jvmTest
./gradlew :client:sdk:iosSimulatorArm64Test
```

`TlsLiveTest` is opt-in. Its SSE case needs the dedicated fixture below, served
with a certificate the simulator trusts; it verifies incremental delivery by
requiring a POST from the first event before the fixture sends the second.
It checks bearer, stream and request headers, cancellation and client-job cleanup.
The fixture also answers the HTTPS connectivity case. It uses
only a synthetic test credential. Do not point this suite at a production Server.

```sh
python3 client/sdk/test@ios/tls-fixture.py --cert /path/to/cert.pem --key /path/to/key.pem
SIMCTL_CHILD_KINUVO_TEST_TLS_ORIGIN=https://trusted-host:9443 \
  ./gradlew :client:sdk:iosSimulatorArm64Test
```

The fixture binds loopback; a remote origin needs an HTTPS proxy to that listener.
Without the environment variable, the TLS suite reports skipped; the common
lifecycle suite still runs.

Tailcat clients hold one shared HTTP forward across bootstrap, SSE and POSTs.
A broken forward is invalidated before the next connection attempt opens another.
An intentional close posts `/events/{id}/close` with the stream's credential,
releasing its resources without waiting for an SSE heartbeat. Unexpected drops
retain the replay buffer. Saved WebSocket addresses are discarded; shared app
state tells the owner to pair again with an HTTP(S) address.

`KinuvoClient.connect()` and `lastConnect` expose `ConnectionDescription`. The current
credential is `client.token`, also delivered through `onToken`. Event families use
`ServerEvent`; only SSE replay positions carry transport sequence numbers.
