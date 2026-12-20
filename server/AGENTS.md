# Server

`plugin-api` is the plugin SPI (`kinuvo.server.plugin`, Koog-free; plugins depend on it, never on `harness/builtin`). `storage` is the SQLite database through Room KMP (`KinuvoDatabase`, [ADR 0052](../docs/adr/0052-storage-on-room.md)); Room types stay internal to it, and each schema change commits its export under `storage/schemas`. `core` holds the KMP implementations. `rpc` is the route registry, one handler per protocol method (`kinuvo.server.rpc`), which hosts hand to `ServerRuntime`. `jvm` is the desktop/CLI host; `embedded` is the on-device host with each phone's plugin list and the Android WebView browser runtime.

- The Session log is the source of truth: runs, decisions and harness options are entries in it, and state is derived from it.
- Every run is delivered through the run inbox (`RunInbox`, claim then ack) and observed through ordered `RunObservers`. Start new delivery paths there, not beside it.
- Runs, built-in and external, go through `Runs`, a facade over each Session's `SessionRunner` (callers admit through `Runs.admit`, naming their busy policy), which opens the Session's harness session once per generation (`ExecutionBindings` keeps an external Session's durable record and recovery): its mailbox handlers never suspend, suspending work (adapters, observers, prepare) runs in the caller or the run's job, and a run's writes go through its `RunStore`, which revocation fences.
- New code takes its clock and dispatchers as parameters so tests can run it in virtual time.
- [ADR 0050](../docs/adr/0050-target-architecture.md) is the direction: `core` shrinks to a kernel, features move out as plugins, file stores move to SQLite through Room. Put new feature code where it can move as a unit.
- Tests: `./gradlew :server:storage:jvmTest`, `:server:core:jvmTest --tests '<suite>*'`, `:server:jvm:test`, `:server:embedded:jvmTest`. A deadlock in these suites shows up in CI as a cancelled job; the `thread-dumps-server` artifact holds the stacks.
