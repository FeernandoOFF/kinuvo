---
title: "One Session runner"
description: "Every Session, built-in or external, is driven by one SessionRunner actor over a Session-lifetime ExecutionSession; Runs, NativeExecution and ExecutionCoordinator's per-Session turn machinery merge into it."
---

Status: Accepted

Implements the "one Session runner" decision of [ADR 0046](0046-agent-owns-harness.md). Keeps the run records of [ADR 0047](0047-runs-and-decisions-in-the-session-log.md) (`RunEndOutcome` unchanged) and the run inbox of [ADR 0048](0048-durable-run-inbox.md).

## Context

Two engines drive Sessions today.

- **Built-in.** `Runs` opens an `ExecutionSession` per run, and `NativeExecution` queues, steers and wakes under `deliveryLock`.
- **External.** `ExecutionCoordinator` keeps a long-lived session per generation. Per-Session work goes through `admission` per Session, global `lock`/`journal`, and the `turns`/`dispatch`/`handoffSent` maps. `AgentExecution` pumps the queue under `management`.

`AgentExecution` branches on `external.owns(id)` in about 15 places. What `prompt()` waits for depends on the harness:

- built-in waits for the turn to end;
- ACP waits for the `session/prompt` response;
- remote waits for acceptance, then polls.

PR2 and PR4 hardened each engine separately.

## Decision

### 1. SessionRunner: an actor with a bounded suspension rule

```kotlin
class SessionRunner {
    suspend fun submit(s: Submission): SubmitResult       // admission; returns once queued, dispatched or refused
    fun requestCancel(reason: CancelReason)                // post only: SubAgents, Teams, budget, Delete
    suspend fun stop()                                     // returns once the Stop pause is durable (or its in-memory fallback set)
    suspend fun cancelQueued(id: String): Boolean
    fun kick()                                             // conflated: wake, readiness, resume, owed result
    suspend fun reconfigure(old: SessionSettings, new: SessionSettings, commit: suspend () -> Unit)  // mode reset + applyOptions
    suspend fun setOption(id: String, value: String): Boolean   // live option on the current generation
    suspend fun resume()
    suspend fun join()                                     // completes after the current run's observers ran
    fun snapshot(): ExecutionSnapshot                      // read from ExecutionState/bindings, not the mailbox
    val state: StateFlow<RunnerState>
}
class Submission(val input: ExecutionInput, val kind: Runs.Kind, val busy: Busy /* Fail | Queue | WaitThenStart */,
                 val onEvent: (suspend (AgentEvent) -> Unit)? = null, val reserved: (suspend () -> Unit)? = null)
class SubmitResult(val runId: RunId?, val queued: Boolean, val outcome: Deferred<RunEndOutcome>?)
```

Answers do not go through the runner. They go through InteractionSets (§4).

#### The suspension rule

A mailbox handler may suspend only on the **allowed** class:

- `RunInbox` (bounded journal IO, self-serialized);
- `SessionLog` / store IO, including `RunStore` writes, which are direct store IO and never go through the mailbox;
- `ExecutionBindings` writes;
- the SubAgents lock, as a **leaf** lock: its holders never await a runner.

It must never suspend on the **forbidden** class:

- another runner;
- an adapter (`ExecutionSession`);
- InteractionSets locks;
- observers;
- prepare (models, attachments, readiness).

Forbidden work runs as runner-owned child jobs that post their result back: open, prepare, the `started`/`ended` observers, submit and drain. A debug-build assertion checks only the forbidden class.

#### States

While a child job runs, the runner sits in a state that blocks admission:

| State | New Turn | Steer | Queue |
|---|---|---|---|
| `Idle`, nothing pending | starts | — | — |
| `Idle`, interactions open | queued (as today) | — | yes |
| `Opening`, `Starting` | queued or refused, by busy policy | — | yes |
| `Running(runId)` | by busy policy | yes | yes |
| `Finishing(runId)` | by busy policy | — | yes |
| `Draining` | refused | refused | refused; internal events still processed |
| `Lost` | queued | — | yes; delivered after resume |

A Turn or Queue to a `Lost` Session is journalled and waits for an explicit resume. That is ADR 0048 behaviour today. 5d-2 changes only the resume: the delivery step resumes the Session by itself.
| `Closed` | refused | refused | refused |

Busy policy, which is today's behaviour:

- **`Fail`:** a user Turn without the queue capability; Scheduler (records `Skipped`); Workflows (`Workflows.kt:271`); Tasks (`TaskDispatcher.kt:70`).
- **`Queue`:** Queue delivery, and a Turn to a Session with open interactions or a Lost Session (journalled, ADR 0048).
- **`WaitThenStart`:** background ToolReports. They wait in memory, as `queued = true` does today, and are not journalled.

Wakes are never submissions. They live only in the inbox and are delivered by the delivery step.

#### Serialized by the mailbox

- admission and the Stop pause;
- steering versus run end. Steer admission keeps its reservation while a child job evaluates `allowed` (SubAgents), then revalidates that the target run is still `Running` before it commits the steer; otherwise the message takes the Turn path;
- take, claim, ack, unclaim and reconcile;
- the wake hand-off;
- generation install, revoke and discard;
- mode reset and handoff;
- resume, delete and drain;
- RunStarted, RunEnded and AG-UI terminal writes.

This replaces:

- `deliveryLock`/`Delivering`;
- `admission(id)`;
- the per-Session part of `management`;
- `Runs.active`;
- the coordinator's `turns`, `dispatch`, `states`, `brokers`, `live` and `handoffSent` maps.

What stays global: `SessionRunners` (lookup, lazy creation, the per-Agent close gate) and `ExecutionBindings` (today's `ExecutionRecovery` store).

#### Cross-runner and SubAgents

Runners and observers post to other runners; they never await them.

`SubAgents` `owe`/`owed`/`delivered` stay **direct `RunInbox` calls**, since RunInbox serializes itself, followed by a conflated `kick()`. There are no mailbox acks from under the SubAgents lock. The reason is lock order: `trySteer`'s `allowed` callback takes the SubAgents lock under the runner's admission (`SubAgents.kt:323`), so the order is runner → SubAgents. A SubAgents lock holder that awaited a runner would invert it and could deadlock.

The cycle becomes:

- The child's `ended` observer job calls `owe` and kicks the parent.
- The parent's Stop calls `cancelChildren`, which uses `requestCancel`.
- A relayed answer goes to the child's InteractionSets.

No handler waits on a runner that may wait on it.

#### `stop()`

Keeps today's order (`AgentExecution.kt:325-336`):

1. `interactions.stop`;
2. `markStopped`;
3. durable pause;
4. cancel the turn;
5. `cancelChildren`.

Steps 1 and 2 run on the caller's side, before anything is posted. Step 3 is a mailbox command, and `stop()` returns once it is done. Steps 4 and 5 are posted.

#### Delivery step

This is the PR4 pump inside the runner. `Backoff` is unchanged. The order is:

1. reconcile idle claims;
2. wake;
3. take.

The first failure, and entering slow mode, log a stack trace.

#### Mailbox

- A **control lane** (bounded) carries API commands, kicks (conflated into one flag) and job results.
- An **event lane** (bounded, with backpressure on the adapter) carries harness events, ordered output → commit → terminal per run.
- `TurnTerminal` is handled only after everything earlier for that run.
- When a runner closes, every pending reply deferred fails with `Closed`, so `SessionRunners.close` can't hang.

#### Runner lifetime

Runners are created lazily. Through 5b they stay in memory for the Server's life. Idle eviction comes in **5c or later**. Durable states (closed, deleted, quarantined) already live in `ExecutionBindings` and `RunInbox`, so eviction loses nothing. Idle external native sessions stay open, as today.

### 2. Run lifecycle

```
admitted → dispatched → accepted | rejected | uncertain → terminal
```

1. **Admitted** (mailbox). Check state and busy policy, reserve the run id, enter `Starting`, claim a queued message.
2. **Start job.**
   - Runs the `started` observers. A veto gives `VetoedRun`, unclaim and backoff.
   - The runner writes `RunStarted`.
   - External only: it then writes the `UserMessage` or `ToolReport` with `inputCheckpoint`/`reportCheckpoint`, then the `ContextHandoff` when one is due. The built-in loop commits its own input.
3. **Dispatched.** `session.submit(input, steering)`. It ends one of three ways:
   - **Accepted** (`ExecutionAcceptance(messageId?)`). The claim becomes ack-eligible together with `admitted(log)`. `acceptedSubmissions` is recorded and the handoff marked seen.
   - **Rejected** (`ExecutionRejected`). This outcome is internal: the log gets `RunEnded` `Failed("rejected")`.
     - Before writing it, the runner discards the run's tail: a tail discard from the run's first input index with `keepSettings = true` (`SessionLog.kt:214-233`, as truncation does in ADR 0047). It covers the `UserMessage`/`ToolReport` and the run's `ContextHandoff`, so a retry doesn't write the handoff twice. `admitted()` and `reportedChildren()` ignore discarded entries, so owed results come back and history isn't duplicated.
     - The skip of the `ended` observers stays limited to kind Report, as today (`ExecutionCoordinator.kt:417`). A rejected user, child or Routine run does run `ended`, with its error, so SubAgents finishes a child turn it marked Running (`SubAgents.kt:121-139`) instead of stranding it.
     - What the client sees changes. Today a rejected user message ends `Failed("Rejected by the harness")`. Now it ends `Failed("rejected")` in the log, and the AG-UI `RunError` reads "The harness refused this message".
     - A wake retries through the inbox `Backoff`, with no extra Notice.
     - A queued message follows ADR 0048: `queued_message_failed`, then ack.
   - **Uncertain**: the connection died, or another error came after dispatch. It is not resent.
     - The log gets a `submission_uncertain` Notice whose id carries the claim id (`submission-uncertain:<id>`), then `RunEnded` `Failed("interrupted")`. The Notice settles the claim durably: `RunInbox.settled` recognizes it, as it does `queued-failed:<id>`.
     - The `ended` observers run, since the harness may have run it.
     - A queued message's claim is acked: at most once beats a double delivery the user can't see. A wake's keys are acked too, since its report may have been taken. `agents_wait` can re-read the result.
     - Crash reconcile uses the same rule. A run with `RunStarted`, no accepted marker and no `RunEnded` is sealed this way. A claim with the marker is settled. Only when the marker is missing does reconcile fall back to `admitted(log)`: acked if the log shows its input, otherwise put back (ADR 0048), because a crash before acceptance is indistinguishable from never sent.
4. **Terminal.** Its sources:
   - `TurnTerminal(runId)`;
   - a failed submit;
   - `HarnessEvent.Lost`, which seals `Failed("Harness connection lost")` (`ExecutionCoordinator.kt:97`);
   - the drain deadline.

   The order is:
   1. `RunEnded`;
   2. `ended` observers (a job);
   3. the AG-UI terminal (`RunFinished`/`RunError`);
   4. release `join`, settle the claim, and run the delivery step.

**Ordering edge cases.**

- A `TurnTerminal` before `submit` returns implies acceptance. A rejection after the terminal is treated as accepted too, matching `AcpReducer.rejected()`, which refuses once the turn is inactive.
- A late `Accepted` for a terminal run only records `acceptedSubmissions`.
- If `Accepted` arrives after a Stop or drain began, the runner calls `cancel()` at once.
- Observers and acks that run after drain or close fall under the drain deadline.

**Terminal ownership.** Once a harness's engine has moved onto the runner, only the runner publishes terminal events. Built-in ownership flips in **5b-1**, external in **5c**. Until then, adapters keep publishing their terminals as today.

**ACP lane gaps (5c):** idle-time commits (the compaction Notice, `unsupported_history_change`) go out under an ended or unknown run id, and the option-refused Notice and the broker's loss writes bypass the lane. Before cutover they must become non-run events or go through `RunStore`. The run kind (approval policy) binds when the prompt is dispatched, never for a refused or queued submit. **Known ACP limitation:** ACP doesn't tag updates with the prompt they belong to, so between dispatch and the prompt reply every update is attributed to the submitted run, and a window event may be wrong. On a refusal the rule is: if nothing of the run has escaped the hold (phase-only), it is discarded silently, or adopted as a harness-initiated turn (`TurnStarted(null)`, its own id) when a harness `running` was observed; if its `TurnStarted` already escaped, it ends with `TurnTerminal(Failed("rejected"))` and the harness's still-running turn continues as a new harness-initiated turn that ends under its own id. The submit result (`ExecutionRejected`) stays authoritative, and the run kind in effect before the dispatch is restored on any refusal. **5c, for ported ACP:** a refused or adopted turn stays active until the harness sends idle, so later submits get busy forever if it never does; bound it (end on the prompt reply with no activity, or a timeout). Which approval policy a harness-initiated turn runs under is decided there too. Session-log run ids versus lane run ids, idle-time commits and broker writes are covered above. The failed-open cleanup test must exercise its `finally` on its own. A submit that finds the harness running a turn is rejected with `ExecutionRejected` before the prompt is sent (the runner retries through the inbox backoff); 5c may replace this with join-and-terminate. Approvals raised during a held turn reach the user before the runner sees its `TurnStarted`; 5c must account for that.

**Harness-initiated turns.** An ACP session running without our prompt reports `TurnStarted(runId?)`. It binds to a dispatched run that has no turn yet; otherwise the runner opens a `kind = harness` run. The ported ACP adapter reports `TurnStarted(null)` for such a turn and ends it under the reducer's own id; mapping it to a run is deferred to 5b/5c.

### 3. The evolved ExecutionSession

```kotlin
// 5a-0, additive: old open(...)/prompt() stay; new members have defaults or bridges.
// PromptBridge wraps an old session: submit calls prompt, and it alone installs the translation of what the state publishes into TurnTerminal (once per run) and Lost (once). A ported adapter gets the same binding without it and reports to binding.events itself.
interface ExecutionFactory {
    suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession
    suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession = binding.bridge { state, broker, scope -> open(config, registration, state, broker, scope) }
}
// Built only by SessionBinding.of (the constructor is private). binding.withEvents(wrap) is the same generation with a wrapped event lane, for decorators.
class SessionBinding private constructor(val state: ExecutionState, val broker: ExecutionBroker, val events: HarnessSink, val store: RunStore, val scope: CoroutineScope, private val terminals: TurnTerminals)
// One per generation; each write names its run and the runner refuses a revoked run's.
fun interface RunStore { suspend fun append(runId: RunId, entries: List<SessionEntry>) }

interface ExecutionSession {
    suspend fun prompt(input: ExecutionInput): ExecutionAcceptance                         // kept until 5d's last commit
    // The default delegates to prompt() and passes the runner's steering through, merged with any already on the input.
    suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance = PromptBridge(this).submit(input, steering)
    // cancel, respond, answer, setOption, close as today
}
sealed interface HarnessEvent {
    data class TurnStarted(val runId: RunId?)
    data class Output(val runId: RunId, val event: AgentEvent)
    data class Commit(val runId: RunId, val entries: List<SessionEntry>)
    data class TurnTerminal(val runId: RunId, val outcome: RunEndOutcome, val usage: RunUsage?)
    data class Background(val task: BackgroundTask)   // BackgroundTask: id, owner, label, active, suspend cancel()
    data class Lost(val reason: String)
}
```

#### Fencing

- Events carry their run id.
- `HarnessSink` and `RunStore` are bound to the generation. Events and `RunStore.append` name their run, and the runner revokes by (generation, run): a write for a revoked run fails. `RunStore` is the port the built-in `RunSession.append` writes through.
- **Server-side tool writes go through the calling run's `RunStore` too.** That includes the `sub_agent_taken` Notice (`SubAgents.kt:277`, today via `harness.log`). Only writes that aren't part of a run are exempt, and they say why: recovery sealing, `queued_message_failed`, `submission_uncertain`, the stalled-delivery warning, settings, Details, and `interaction_resolved`. InteractionSets writes decision records itself, and its retries may outlive the run (§4).
- Revoking a run or generation closes its ports and waits for in-flight port writes (bounded store IO) before `RunEnded` is written. A late write fails and is logged.
- **Exactly once.** `TurnTerminal` is reported once per run id and `Lost` once per generation (the dedupe sets grow by one entry per run of a generation). A late cancelled finish after a terminal is dropped. A cancelled finish of a run with `onSetupFailure` is held at its position in the consumer, so later events (Lost) stay behind it, until the run's prompt returns. The outcome is decided when the prompt returns, or at once if the execution is lost first (Lost never waits on a prompt), with `Runs`' precedence: a stop gives `Cancelled`, else a recorded setup failure, or a prompt that threw without one, gives `Failed`(message), else `Cancelled`. A stop is the bridge's `cancel()` or the submit caller's cancellation (a `CancellationException` from prompt). The callback only records the failure, so a callback that waits for the terminal would wait on the prompt that is waiting on it. The hold is only as bounded as `prompt` for a harness whose prompt outlives its cancelled finish, except for Lost. Watch fields are volatile: the prompt's coroutine writes them and the consumer reads them. **5b/5c notes:** a run in flight at a loss keeps its watch and gets no `TurnTerminal`, so the runner must end in-flight runs on `Lost` itself; a retry after a Lost-failed open needs a fresh binding (generation); ACP generates its own run ids (`AcpReducer.kt:30`): the ported adapter's lane carries the requested run id while its sink keeps the reducer's, so **5c gate:** before cutover the Session log's run ids and the runner's `RunEnded` must agree, either by the reducer adopting the requested id or by the log mapping them, and 5c states which; a scope already cancelled at `bridge` means the generation is dead; a `cancel()` before the watch is registered isn't recorded, as in legacy `Runs`. The outcome is decided by the first transition: a failure recorded after the loss is ignored, and `cancel()` reaches the watch until it is settled. Before 5b, define and test the cutoff for a stop after a loss when a setup failure is already recorded (today `Cancelled` if the consumer hasn't settled the watch yet, else `Failed`), and the window where the state is `Lost` but the legacy sink is still suspended, so a setup failure recorded then still gives `Failed`. **Remote port (5a-3):** the ported path uses one id per turn for the lane, the sink terminal and the Session log: the requested run id for a dispatched turn, one id minted at the start for a turn the source starts itself (`TurnStarted(null)`). For the Session log the ids agree, but the runner still has to adopt the first unknown id after `TurnStarted(null)` (or `TurnStarted` gains the minted id and an initiated flag); that is a 5b decision, the same one ACP needs. The legacy path still mints a fresh id at idle. **5c, for ported Remote:** a snapshot can mix a source-initiated turn's output or stop reason into the dispatched run, and the fix is protocol-level (`send` returns a turn id, snapshots carry turn boundaries), which we can do since we own the Remote protocol. Remote approvals and the broker's Lost phase bypass the lane and must go through it. If the sink cancels itself while ending a run, the adapter reports Lost and retires the binding, so the runner ends the run and later submits fail as lost. Inherited from legacy: an uncertain send (accepted, but the call throws) can send twice, and a run can end early when `send` returns before the source snapshot leaves Idle. ACP's `AcpLane` and `EventLane` duplicate the consumer; fold ACP onto `EventLane` later.
- **Binding-owned, ordered delivery.** `ExecutionState` queues RunFinished/RunError/Lost into a per-binding unbounded channel under its lock with `trySend`, so a publisher never suspends, drains or emits. `bridge` starts one consumer in the binding's scope that applies the dedupe and emits to the lane in order; a lane failure on one event is skipped and the next still goes out. Closing the session stops the consumer and drops what is queued. `HarnessSink.emit` after revoke or close must return or throw promptly (a closed port drops). A state is bridged once (installed under the state's lock; a failed open resets it). `close()` is what ends the consumer, so it is required and `binding.scope` must not be joined before it; the scope must not be Unconfined.
- **Terminal barrier.** `TurnTerminal` is reported only after every commit producer has stopped: the turn job, MCP tool calls and ACP collectors. The runner revokes a run's ports before writing `RunEnded`.
- The generation guard compares against `record.generation`, and `states[]` goes away.

#### Steering

Steering keeps pull semantics. A runner-owned `SteeringSource` drains steering, the pending wake and retry wakes together at the adapter's safe points. It is fenced to the target run and closed on `TurnTerminal`, and leftovers are requeued with fresh attempt ids. Wakes still fold into a running built-in turn. Without `steer`, wakes wait for the next turn.

#### Resources

- The built-in session is a light per-Session object. Model, tools, MCP lease, tracing, settings and Memory are resolved per turn.
- `ExecutionState` resets `resolved`/`toolStarted` per turn.
- The turn job is a child of the runner.
- Background tasks (id, owner, cancel) and the server-owned background ToolReports add up to one busy signal, used for switch blocking and drain.

#### Adapters

| Adapter | Accepted | TurnTerminal | Steer |
|---|---|---|---|
| Built-in | after the loop commits the user message | loop end, reported by the adapter itself to `binding.events` (5a-1: `TurnStarted`; `Output` mirrors every Session-sink event except the turn's own `RunStarted`/`RunFinished`/`RunError`, which `TurnStarted` and `TurnTerminal` carry, so the runner never sends them twice; `TurnTerminal` without usage, exactly once, after the sink got its completion and matching it). The Session sink stays identical to the legacy path, including the cancelled `RunFinished` of a setup failure; the lane gets `Failed(message)` directly, before the caller's callback. An exception past setup gives the lane `Failed(message)` and still propagates. A lane that fails drops the event; it never fails the turn. A stopped turn still owes the lane its terminal, and `close()` is what releases a send a full lane holds. Reflection isn't submitted through a ported session (5b-4). No `Commit`: the loop writes through its store | yes (safe-point drain) |
| ACP | the `session/prompt` response (messageId). `reducer.submitted()` is bookkeeping before the send. | the adapter reports it itself from `state_update idle` + stopReason (`AcpReducer.finish`; 5a-2: `TurnStarted` with the requested id or null, `Output` and `Commit` mirrored by `AcpLane`, one `TurnTerminal` published with the sink's completion, `Lost` once with no terminal). The requested run id binds when the prompt is dispatched, and submits are serialized. The lane holds the submitted turn's events, and only those, until it can no longer be rejected (first non-phase output or the prompt response), so a rejected submit stays silent and earlier harness events still go out. The lane is an unlimited queue with one consumer owned by the binding's scope; nothing sends under a reducer, session or lane lock, and closing the session or cancelling the scope stops it. | none: ACP advertises no steering, `submit` ignores the source |
| Remote Kinuvo | `RemoteExecution` prompt call returns | today's `activeTurn`/submission-epoch guard, unchanged; 5a-3: the adapter reports `TurnStarted` (the requested id, or null when the source starts a turn itself), `Output`, `Commit`, one `TurnTerminal` recorded right after the sink's terminal publish succeeds, and `Lost` once (also when the sink throws). Events go through an `EventLane` (harness/api): an unlimited queue with one consumer owned by the binding's scope, `send` never suspends, `close()` drops what is buffered. A submit that finds a turn in flight (ours or the source's) is rejected with `ExecutionRejected` before the send; the source's own rejection already arrives before anything is queued, so there is no hold. | none: the source has no steering channel, so `submit` ignores the `SteeringSource` |
| KinuvoMCP decorator | lease starts on submit | wraps the lane with `binding.withEvents`; ends the lease in-band before forwarding `TurnTerminal`/`Lost` | — |

#### Reflection

Today `AgentRuntime.reflect` (`AgentRuntime.kt:124-130`) opens a built-in session and calls `prompt`. 5a keeps the old `open` and `prompt`, so it doesn't affect Reflection. **5b-4** gives Reflection a direct built-in entry point (`NativeHarness.reflect(...)`, new), before 5d removes `prompt()`.

### 4. Answers and decisions

InteractionSets stays outside the mailbox. The path:

1. SubAgents relay;
2. `checkAnswer`;
3. staging, grouping and timeouts;
4. Stop fence;
5. release to the session.

The fence also covers close, reconfigure and generation revoke. Answers to a revoked generation are refused.

Decision logging keeps the owner's order:

- **Built-in:** `interaction_resolved` is logged before release (ADR 0047). If persisting fails, nothing is released, the request stays pending and another answer is allowed. Its pending requests live in the turn's `ToolGate`, and they register with InteractionSets through the same `PendingDecision` view.
- **External:** logged after the authority (the harness) accepted the answer. A refused answer leaves no record. **This supersedes ADR 0047's "logged before the tool resumes" for external harnesses**: the harness resumes as it accepts. If the record then fails, the answer is not re-asked. The runner retries the write with the delivery `Backoff`, and posts a `decision_unrecorded` Notice once it goes slow. Both are new behaviour.

**Approvals** use a lossless internal union, `PendingDecision`:

- typed options: AllowOnce, AllowForSession, AllowAlways, RejectOnce, RejectAlways;
- denial notes;
- questions;
- Connect.

Each carries its authority and an optional harness option id. `interaction_resolved.decision` stays as today and gains a `kind` field (tolerant readers). The built-in "denial as failed tool" difference (HarnessContractTest:338) is an intentional capability difference.

### 5. Shutdown and drain

`SessionRunners.close(grace = 5 s)` drains all runners in parallel:

1. Public admission closes at once. Internal events keep being processed.
2. Each runner posts `cancel()` to its active turn. A timer posts `DrainDeadline`, and no handler waits on it. Until 5d-3, an external runner doesn't cancel. It closes the binding, and the run seals as Lost: `Failed("Harness connection lost")`, as today.
3. A `TurnTerminal` before the deadline seals the run `Cancelled`.
4. At the deadline, the run's producers are revoked and it is sealed `Failed("interrupted")`.
5. Then:
   - claims of runs that took nothing are put back;
   - bindings are closed;
   - pending deferreds fail.

The embedded host keeps `stopWaiting`/`stopRuns` on top of this.

### 6. Where today's guarantees live

| Guarantee | After |
|---|---|
| One RunStarted/RunEnded per run; startup `interrupted` | runner lifecycle (§2); startup sealing unchanged |
| Decisions once, ordered | InteractionSets plus `ExecutionState.resolve` (§4) |
| Draft/checkpoint journal: 250 ms flush, `commit_conflict`, `execution_interrupted` | external sink wrapper owned by the runner; same records |
| `inputCheckpoint`/`reportCheckpoint` | start job (§2) |
| submissionId dedup, including cross-Session and "reused with different content" | admission over `ExecutionBindings.submissions` (cross-Session lookup stays global) |
| `submission_uncertain` at recovery | recovery, plus the uncertain rule (§2) |
| Mode reset, handoff, applyOptions | `reconfigure`: refused while busy; forget ref durably, revoke, reopen; handoff written at the next start, seen on acceptance |
| `inUse`/`agentInUse` | open binding or `Opening`, via `SessionRunners` |
| `registry.negotiated` + `readinessChanged` on open | open job's result handler |
| RequiresAction | `ExecutionState.request`, unchanged |
| Claim/ack, fresh attempt ids, `queued-failed`, quarantine | one delivery step; `RunInbox` unchanged |
| Recovery barrier | `SessionRunners.start()` after recovery; commands wait on `ready` |
| Generation guards | bound ports; `record.generation`; `mutateIf` |
| Observers in order, with veto; `join` after observers | runner jobs (§2) |

### 7. Runs.start callers and Runs state

| Caller | Ported to |
|---|---|
| Scheduler | `Fail` → `Skipped`; `reserved` records Running; silent-run truncation runs in the `ended` handler |
| Workflows | `Fail` as today; awaits `outcome`; settings restore; approvals via InteractionSets |
| TaskDispatcher | `Fail` as today, plus the `onEvent` tap |
| Background ToolReports | `WaitThenStart`, in memory, kind Report |
| Admin `close`/`reopen`/`anyActive` | `SessionRunners` per-Agent gate |
| ServerRuntime `stopWaiting`/`stopRuns`, embedded policy | `SessionRunners.close`/`stopAll` |
| `runs.activity` → `ServerRuntime.runActivity` (`apps/ios/src/IosEmbedded.kt:154`) | `SessionRunners.activity` (runs + steps, same flow) |
| LiveCallBridge | `join` |

### Converged `differs:` (5d)

| Marker | Commit |
|---|---|
| :270 (steer refused, second turn refused) | **5d-1 steer:** capability-driven; without steer, a Turn while running queues |
| :497 (a Turn to a Lost Session needs resume) | **5d-2 auto-resume:** a Turn on `Lost` queues (state table), and a Lost Session with queued input or a wake resumes itself from the delivery step. Per-runner `Backoff`, plus a global cap on concurrent resumes at boot. Sessions the user archived, deleted or closed never auto-resume. |
| :550 (external resumed before its queue) | **5d-2 auto-resume** |
| :531 (graceful restart: Failed vs Cancelled) | **5d-3 graceful drain:** both `Cancelled`. Kept through 5c. |
| (none) symmetric `cancelled` | **5d-4:** adds a marker-free contract test that the `cancelled` observer and `RunFinished(cancelled)` fire for both |
| :318 (decision string) | **5d-5 approval union:** the assertion moves to `kind`; `decision` keeps per-harness strings |

The last 5d commit removes `prompt()`/`PromptBridge`.

## Migration

Every step keeps the CI modules and HarnessContractTest (2× `--rerun`) green.

- **5a-0 — additive types.** `HarnessEvent`, `SessionBinding`, `SteeringSource`, `RunStore`, `PromptBridge`, and default `open(binding)`/`submit`. No adapter is ported. The ~12 test fakes compile unchanged.
  - Test changes: none, only additions.
- **5a-1..n — one adapter per commit:** built-in, ACP, remote, MCP decorator. Old engines still drive, and adapters keep publishing terminals.
  - Test changes: adapter unit tests added.
- **5b-1 — runner for built-in, adapter still opened per run.** Built-in terminal ownership flips to the runner. The `NativeExecution` pump, steering, wakes and stop move in; `Runs` becomes a facade.
  - Test changes: QueuedDeliveryTest/RunsTest wiring only.
- **5b-2 — built-in session opened once per Session.**
  - Test changes: a per-turn resource invariant test is added.
- **5b-3 — Runs.start callers** (§7).
  - Test changes: Scheduler, Workflow and Task tests change construction only. Busy behaviour is unchanged, so their assertions are too.
- **5b-4 — Reflection entry point.** Delete server-core `NativeExecution.kt`, `Runs.start` and `Delivering`.
- **5c — external onto the runner.** External terminal ownership flips. `ExecutionCoordinator` shrinks to `ExecutionBindings`, and `external.owns`, the pump, `settle` and Session `management` go away. Runner idle eviction may land here or later. Today's external shutdown outcome is kept.
  - Test changes: ExecutionCoordinatorTest is ported with the same cases. Contract tests are unchanged, including :531.
- **5d — convergences** (table above). The only test change is each commit's own marker.

Extra gates for 5b to 5d:

- 5b-1: the built-in loop still writes through its own store, not `binding.store`, so `RunStore` revocation doesn't fence it yet; `TurnTerminal` needs usage once the runner writes `RunEnded`; `SteeringSource.drain()` must never wait on the runner mailbox; revoking a port cancels the lane channel so a suspended sender is released; a failed submit is sealed by the runner, the one exception to exactly-once, and needs its own test before cutover; the runner releases the lane concurrently with the turn, not after `submit` returns (a stopped turn's terminal send waits for it), and accepts a `TurnTerminal` for a run whose `TurnStarted` it never saw (a stop during the first publish);
- every `by` decorator (factory or session, including test fakes) overrides `open(binding)` and `submit`, or the new defaults bypass it;
- remote polling (epoch);
- MCP terminal-versus-tool races;
- Workflow approvals;
- Routine cleanup (truncation, Skipped);
- embedded lifecycle.

## Risks and what to test

- **Forbidden suspension in a handler.** Debug assertion. Loop stop-during-setup, stop-versus-admission and the parent/child cancel/finish/relay cycle 50×.
- **Lost or duplicate terminals across the ownership flips (5b-1, 5c).** Scripted fakes send duplicate, late and out-of-order terminals and stale generations.
- **Unfenced writes.** Built-in tools, MCP calls or `sub_agent_taken` after a terminal; revocation tests on `RunStore`/`HarnessSink`.
- **Rejected and uncertain runs.** Discarded input is ignored by `admitted`/`reportedChildren`; owed results return; a wake retries without a Notice; an uncertain run acks its claim; crash reconcile follows the same rules.
- **Steering and wakes.** SubAgentsTest batching; "steering that misses the last request"; leftovers requeued.
- **Outcome change in 5d-3.** Graceful ACP becomes `Cancelled`; grace expiry gives `Failed("interrupted")`.
- **Auto-resume storms.** A Lost ACP with queued input resumes once; a failure backs off; the boot cap holds.
- **Approvals.** `kind` tolerated by readers; a refused external answer leaves no record; a failed external record retries without a re-ask.
