package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.harness.builtin.AgentModel
import kinuvo.protocol.capability.CapabilityState
import kinuvo.protocol.model.ModelInfo
import kinuvo.server.execution.InboxJournal
import kinuvo.server.execution.DeliveryRetry
import kinuvo.server.execution.InboxMessage
import kinuvo.server.execution.InboxRecord
import kinuvo.server.execution.RoomInboxJournal
import kinuvo.server.execution.NativeExecution
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.storage.SubmissionReceipt
import kinuvo.server.storage.SubmissionOutcome
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kinuvo.server.execution.settled
import kotlin.test.*

private suspend fun awaitPumpIdle() = delay(200)

private class QueuedDeliveryTestFixture {
    val agent = AgentId("test")
    /** When set, opening a run's execution waits for it, to stop the run while it is still being set up. */
    var opening: CompletableDeferred<Unit>? = null
    val openingStarted = CompletableDeferred<Unit>()
    /** A journal whose writes fail while [failing], or for records [failsFor] picks. */
    @Volatile var failing = false
    @Volatile var failsFor: (InboxRecord) -> Boolean = { false }
    @Volatile var failed = 0
    /** Told of each journal write before it happens. */
    @Volatile var saving: suspend (InboxRecord) -> Unit = {}
    /** Told of each journal write once it is saved. */
    @Volatile var saved: suspend (InboxRecord) -> Unit = {}
    /** Built on the first [exercise], from its RuntimeFixture's dispatcher, and reused across a test's later restarts. */
    private var _database: KinuvoDatabase? = null
    private var _journal: InboxJournal? = null
    val journal: InboxJournal get() = requireNotNull(_journal) { "exercise() has not run yet" }
    fun cleanup() = _database?.close()
    var retry = DeliveryRetry()
    /** Told of each run, e.g. to stop Sessions from inside a run's end like SubAgents does. */
    val observers = RunObservers()
    /** Holds the first run of "held" after its admission, as if composing it, until it is stopped. */
    val holding = CompletableDeferred<Unit>()
    private var held = false
    /** A new NativeExecution on the current exercise's runtime and journal, as after a restart. */
    lateinit var restarted: () -> NativeExecution
    lateinit var restartedRuns: Runs
    /** The current exercise's Session log, to write to. */
    lateinit var log: SessionLog
    /** The current exercise's Session log. */
    lateinit var entries: suspend (SessionId) -> List<SessionEntry>
    lateinit var receipt: suspend (SendParams) -> SubmissionReceipt?
    /** Whether the Agent's model is ready; the provider reports it while [managed]. */
    @Volatile var ready = true
    var managed = false
    val provider = object : TestModelProvider {
        override val id = "test"
        override suspend fun models() = listOf(ModelInfo("tools", tools = true))
        override fun model(config: AgentConfig): AgentModel = error("Runs use the fake execution")
        override suspend fun availability(model: String) = if (ready) CapabilityState() else CapabilityState.unavailable("Model is not downloaded")
    }

    fun exercise(test: suspend (NativeExecution, Channel<String>, Channel<Unit>, Runs, SessionId) -> Unit): Unit = runBlocking {
        withTimeout(15_000) {
            val fixture = RuntimeFixture(providers = if (managed) listOf(provider) else emptyList())
            if (_journal == null) {
                val database = KinuvoDatabase.inMemory(fixture.sources.dispatchers.default)
                _database = database
                _journal = object : InboxJournal {
                    val inner = RoomInboxJournal(database)
                    override suspend fun load() = inner.load()
                    override suspend fun save(record: InboxRecord) { saving(record); if (failing || failsFor(record)) { failed++; error("Disk full") }; inner.save(record); saved(record) }
                    override suspend fun delete(agentId: AgentId, sessionId: SessionId) { check(!failing) { "Disk full" }; inner.delete(agentId, sessionId) }
                }
            }
            val runtime = if (managed) fixture.runtime() else fixture.runtime(kinuvo.testing.harness.scriptedModel { _, _ -> kotlinx.coroutines.flow.emptyFlow() })
            val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
            val started = Channel<String>(Channel.UNLIMITED)
            val release = Channel<Unit>(Channel.UNLIMITED)
            val factory = object : ExecutionFactory {
                override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = opened(state)
                private suspend fun opened(state: ExecutionState): ExecutionSession {
                    opening?.let { openingStarted.complete(Unit); it.await() }
                    return session(state)
                }
                private fun session(state: ExecutionState) = object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities()
                    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                        val sink = state.boundSink()
                        sink.publish(AgentEvent.RunStarted(requireNotNull(input.runId)))
                        if (input.text == "held" && !held) { held = true; holding.complete(Unit); awaitCancellation() }
                        started.send(input.text)
                        if (input.text == "stubborn") { withContext(NonCancellable) { release.receive() }; currentCoroutineContext().ensureActive() } else release.receive()
                        val steering = if (input.text == "no-safe-point") emptyList() else input.steering()
                        sink.commit(steering)
                        if (input.text == "first" && steering.isNotEmpty()) assertEquals(listOf("adjust"), steering.map { assertIs<SessionEntry.UserMessage>(it).text })
                        sink.publish(if (input.text == "fail") AgentEvent.RunError(requireNotNull(input.runId), "failed") else AgentEvent.RunFinished(requireNotNull(input.runId)))
                        return ExecutionAcceptance()
                    }
                    override suspend fun cancel() {}
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
            val runs = Runs(runtime.log, scope, factory, runtime.sources.ids, observers, journal)
            val session = runtime.newSession(fixture.agent).id
            entries = { runtime.store.entries(fixture.agent.id, it) }
            log = runtime.log
            receipt = { runtime.submissionReceipts.get(it) }
            restarted = {
                restartedRuns = Runs(runtime.log, scope, factory, runtime.sources.ids, observers, journal)
                NativeExecution(runtime, restartedRuns, scope, { fixture.agent }, { ServerCapabilities("test") }, { _, _ -> }, { _, _ -> }).also { it.retry = retry }
            }
            val native = NativeExecution(runtime, runs, scope, { fixture.agent }, { ServerCapabilities("test") }, { _, _ -> }, { _, _ -> }).also { it.retry = retry }
            try { test(native, started, release, runs, session); runs.join(session) }
            finally { scope.cancel(); scope.coroutineContext.job.join(); runtime.close() }
        }
    }
}

val QueuedDeliveryTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { QueuedDeliveryTestFixture() } closeWith { cleanup() } asContextForEach {
        test("queue is fifo and cancel removes only waiting messages") {
            with(it) {
                exercise { native, started, release, _, session ->
                    native.send(SendParams(agent, session, "first"))
                    assertEquals("first", started.receive())
                    val second = native.send(SendParams(agent, session, "second", delivery = SendDelivery.Queue))
                    native.send(SendParams(agent, session, "third", delivery = SendDelivery.Queue))
                    native.send(SendParams(agent, session, "fourth", delivery = SendDelivery.Queue))
                    native.cancelQueued(CancelQueuedParams(agent, session, second.runId.value))
                    release.send(Unit)
                    assertEquals("third", started.receive())
                    release.send(Unit)
                    assertEquals("fourth", started.receive())
                    release.send(Unit)
                }
            }
        }

        test("stop keeps queue until an explicit turn and steer after end starts a turn") {
            with(it) {
                exercise { native, started, release, runs, session ->
                    native.send(SendParams(agent, session, "first"))
                    started.receive()
                    native.send(SendParams(agent, session, "waiting", delivery = SendDelivery.Queue))
                    native.stop(session)
                    runs.join(session)
                    yield()
                    assertTrue(started.tryReceive().isFailure)
                    native.send(SendParams(agent, session, "resume", delivery = SendDelivery.Steer))
                    assertEquals("resume", started.receive())
                    release.send(Unit)
                    assertEquals("waiting", started.receive())
                    release.send(Unit)
                }
            }
        }

        test("steer is taken after in flight work without starting another run") {
            with(it) {
                exercise { native, started, release, runs, session ->
                    native.send(SendParams(agent, session, "first"))
                    started.receive()
                    native.send(SendParams(agent, session, "adjust", delivery = SendDelivery.Steer))
                    assertTrue(started.tryReceive().isFailure)
                    release.send(Unit)
                    runs.join(session)
                }
            }
        }

        test("steering that misses the last request runs as a new turn") {
            with(it) {
                exercise { native, started, release, _, session ->
                    native.send(SendParams(agent, session, "no-safe-point"))
                    started.receive()
                    native.send(SendParams(agent, session, "adjust", delivery = SendDelivery.Steer))
                    release.send(Unit)
                    assertEquals("adjust", started.receive())
                    release.send(Unit)
                }
            }
        }

        test("a send while the last run's observers still run waits out its cleanup and keeps its steering") {
            with(it) {
                val cleaning = CompletableDeferred<Unit>()
                val cleanup = CompletableDeferred<Unit>()
                observers.register(object : RunObserver {
                    override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) {
                        if (cleaning.complete(Unit)) cleanup.await()
                    }
                })
                exercise { native, started, release, runs, session ->
                    val waiting = CompletableDeferred<Unit>()
                    runs.awaitingEnd = { waiting.complete(Unit) }
                    native.send(SendParams(agent, session, "first"))
                    assertEquals("first", started.receive())
                    release.send(Unit)
                    cleaning.await()
                    assertEquals(SessionStatus.Running, log.status(session))
                    val second = async { native.send(SendParams(agent, session, "second")) }
                    // Released either way, so a send that never waits fails here rather than hanging the run's cleanup.
                    try { waiting.await() } finally { cleanup.complete(Unit) }
                    second.await()
                    assertEquals("second", started.receive())
                    // The first run's end closed only its own steering, so this one still takes it.
                    native.send(SendParams(agent, session, "adjust", delivery = SendDelivery.Steer))
                    release.send(Unit)
                    runs.join(session)
                    assertTrue(started.tryReceive().isFailure)
                    assertEquals(listOf("first", "second", "adjust"), entries(session).filterIsInstance<SessionEntry.UserMessage>().map { m -> m.text })
                }
            }
        }

        test("a send while a stopped run's observers still run resumes the inbox after that run's end paused it") {
            with(it) {
                val cleaning = CompletableDeferred<Unit>()
                val cleanup = CompletableDeferred<Unit>()
                observers.register(object : RunObserver {
                    override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) {
                        if (cleaning.complete(Unit)) cleanup.await()
                    }
                })
                exercise { native, started, release, runs, session ->
                    val waiting = CompletableDeferred<Unit>()
                    runs.awaitingEnd = { waiting.complete(Unit) }
                    native.send(SendParams(agent, session, "first"))
                    assertEquals("first", started.receive())
                    native.stop(session)
                    cleaning.await()
                    assertEquals(SessionStatus.Running, log.status(session))
                    val second = async { native.send(SendParams(agent, session, "second")) }
                    // Released either way, so a send that never waits fails here rather than hanging the run's cleanup.
                    try { waiting.await() } finally { cleanup.complete(Unit) }
                    second.await()
                    assertEquals("second", started.receive())
                    native.send(SendParams(agent, session, "third", delivery = SendDelivery.Queue))
                    release.send(Unit)
                    assertEquals("third", started.receive())
                    release.send(Unit)
                }
            }
        }

        test("a QueueIfBusy send while a stopped run is still ending lifts the pause and runs after what was queued") {
            with(it) {
                exercise { native, started, release, runs, session ->
                    native.send(SendParams(agent, session, "stubborn"))
                    assertEquals("stubborn", started.receive())
                    native.send(SendParams(agent, session, "waiting", delivery = SendDelivery.Queue))
                    native.stop(session)
                    assertTrue(runs.isActive(session))
                    native.send(SendParams(agent, session, "second", delivery = SendDelivery.QueueIfBusy))
                    release.send(Unit)
                    assertEquals("waiting", started.receive())
                    release.send(Unit)
                    assertEquals("second", started.receive())
                    release.send(Unit)
                }
            }
        }

        test("a run stopped while it is set up ends without deadlocking its sender") {
            with(it) {
                opening = CompletableDeferred()
                exercise { native, _, _, runs, session ->
                    val sending = async { runCatching { native.send(SendParams(agent, session, "first")) } }
                    openingStarted.await()
                    runs.stop(session)
                    opening!!.complete(Unit)
                    assertIs<Runs.StoppedBeforeStart>(withTimeout(5_000) { sending.await() }.exceptionOrNull())
                }
            }
        }

        test("an observer that stops a Session while a queued run is stopped during setup doesn't deadlock delivery") {
            with(it) {
                opening = CompletableDeferred()
                lateinit var stopping: suspend (SessionId) -> Unit
                observers.register(object : RunObserver {
                    override suspend fun cancelled(session: SessionId) = stopping(session)
                })
                exercise { native, started, release, runs, session ->
                    stopping = { native.stop(it) }
                    native.send(SendParams(agent, session, "first", delivery = SendDelivery.Queue))
                    openingStarted.await()
                    runs.stop(session)
                    opening!!.complete(Unit)
                    withTimeout(5_000) { while (runs.isActive(session)) delay(10) }
                    native.send(SendParams(agent, session, "next"))
                    assertEquals("next", withTimeout(5_000) { started.receive() })
                    release.send(Unit)
                }
            }
        }

        test("a shutdown between a delivery's closing check and its admission puts the claimed message back") {
            with(it) {
                exercise { native, started, release, runs, session ->
                    native.send(SendParams(agent, session, "first"))
                    started.receive()
                    val waiting = native.send(SendParams(agent, session, "waiting", delivery = SendDelivery.Queue))
                    val claimed = CompletableDeferred<Unit>()
                    val putBack = CompletableDeferred<Unit>()
                    saving = { record ->
                        if (record.queued.any { m -> m.claimed }) {
                            saving = {}
                            saved = { after -> if (after.queued.map { m -> m.id to m.claimed } == listOf(waiting.runId.value to false)) putBack.complete(Unit) }
                            runs.shutdown()
                            claimed.complete(Unit)
                        }
                    }
                    release.send(Unit)
                    claimed.await()
                    withTimeout(5_000) { putBack.await() }
                    assertEquals(listOf(waiting.runId.value to false), journal.load().single().queued.map { m -> m.id to m.claimed })
                    assertTrue(entries(session).none { e -> e is SessionEntry.Notice && e.code == "queued_message_failed" })
                }
            }
        }

        test("a claim a crash cut short is delivered once, and one its run took is not delivered again") {
            with(it) {
                exercise { native, started, release, _, session ->
                    val taken = InboxMessage("taken", SendParams(agent, session, "taken"), "User", claimed = true)
                    val lost = InboxMessage("lost", SendParams(agent, session, "lost"), "User", claimed = true)
                    val log = listOf(SessionEntry.RunStarted("taken", "user", "kinuvo"), SessionEntry.UserMessage("taken"))
                    native.recover(InboxRecord(agent, session, listOf(taken, lost, InboxMessage("next", SendParams(agent, session, "next"), "User"))), log)
                    assertEquals("lost", started.receive())
                    release.send(Unit)
                    assertEquals("next", started.receive())
                    release.send(Unit)
                    assertTrue(withTimeoutOrNull(200) { started.receive() } == null)
                }
                assertEquals(emptyList(), journal.load())
            }
        }

        test("a recovered message waits for its model instead of being lost") {
            with(it) {
                managed = true
                ready = false
                exercise { native, started, release, _, session ->
                    native.recover(InboxRecord(agent, session, listOf(InboxMessage("later", SendParams(agent, session, "later"), "User"))), emptyList())
                    assertTrue(withTimeoutOrNull(200) { started.receive() } == null)
                    assertEquals(listOf("later"), journal.load().single().queued.map { it.id })
                    ready = true
                    native.retry()
                    assertEquals("later", started.receive())
                    release.send(Unit)
                }
            }
        }

        test("a Stop's pause is journalled with the queue, and a restored one holds it") {
            with(it) {
                exercise { native, started, _, runs, session ->
                    native.send(SendParams(agent, session, "first"))
                    started.receive()
                    native.send(SendParams(agent, session, "waiting", delivery = SendDelivery.Queue))
                    native.stop(session)
                    runs.join(session)
                    val record = journal.load().single()
                    assertTrue(record.stopped)
                    assertEquals(listOf("waiting"), record.queued.map { it.params.text })
                }
                exercise { native, started, _, _, session ->
                    val record = journal.load().single()
                    native.recover(record.copy(sessionId = session, queued = record.queued.map { it.copy(params = it.params.copy(sessionId = session)) }), emptyList())
                    assertTrue(withTimeoutOrNull(200) { started.receive() } == null)
                }
            }
        }

        test("shutdown while a queued run is being set up keeps the message for after the restart") {
            with(it) {
                opening = CompletableDeferred()
                exercise { native, _, _, runs, session ->
                    native.recover(InboxRecord(agent, session, listOf(InboxMessage("later", SendParams(agent, session, "later"), "User"))), emptyList())
                    openingStarted.await()
                    native.close()
                    runs.stop(session)
                    opening!!.complete(Unit)
                    runs.join(session)
                    awaitPumpIdle()
                    assertEquals(listOf(InboxMessage("later", SendParams(agent, session, "later"), "User")), journal.load().single().queued)
                }
                opening = null
                exercise { native, started, release, _, session ->
                    val record = journal.load().single()
                    native.recover(record.copy(sessionId = session, queued = record.queued.map { it.copy(params = it.params.copy(sessionId = session)) }), emptyList())
                    assertEquals("later", started.receive())
                    release.send(Unit)
                }
            }
        }

        test("a queued receipt stopped before admission links only its later run") {
            with(it) {
                opening = CompletableDeferred()
                exercise { native, started, release, runs, session ->
                    val params = SendParams(agent, session, "later", submissionId = "submission", delivery = SendDelivery.Queue)
                    val original = native.send(params)
                    openingStarted.await()
                    runs.stop(session)
                    opening!!.complete(Unit)
                    runs.join(session)
                    awaitPumpIdle()
                    assertNull(receipt(params)?.consumption)
                    opening = null
                    native.send(SendParams(agent, session, "resume"))
                    assertEquals("resume", started.receive())
                    release.send(Unit)
                    assertEquals("later", started.receive())
                    val consumed = assertNotNull(receipt(params)?.consumption)
                    assertEquals(SubmissionOutcome.Consumed, consumed.outcome)
                    assertNotEquals(original.runId.value, consumed.runId)
                    assertEquals(consumed.runId, consumed.attemptId)
                    assertEquals(original, native.send(params))
                    release.send(Unit)
                }
            }
        }

        test("a queued message that fails for good is recorded in the log before it leaves the journal") {
            with(it) {
                exercise { native, _, _, _, session ->
                    val broken = InboxMessage("broken", SendParams(agent, session, "broken", attachments = listOf("missing")), "User")
                    native.recover(InboxRecord(agent, session, listOf(broken)), emptyList())
                    suspend fun failures() = entries(session).filterIsInstance<SessionEntry.Notice>().filter { it.code == "queued_message_failed" }
                    val notice = withTimeout(5_000) { while (failures().isEmpty()) delay(10); failures().single() }
                    assertEquals("queued-failed:broken", notice.id)
                    withTimeout(5_000) { while (journal.load().isNotEmpty()) delay(10) }
                }
            }
        }

        test("cancelling a queued message that waits for readiness lets the next one run") {
            with(it) {
                managed = true
                ready = false
                exercise { native, started, release, _, session ->
                    val queued = listOf("blocked", "next").map { InboxMessage(it, SendParams(agent, session, it), "User") }
                    native.recover(InboxRecord(agent, session, queued), emptyList())
                    assertTrue(withTimeoutOrNull(200) { started.receive() } == null)
                    ready = true
                    native.cancelQueued(CancelQueuedParams(agent, session, "blocked"))
                    assertEquals("next", started.receive())
                    release.send(Unit)
                }
            }
        }

        test("a Stop while a queued run is set up keeps its message and pauses the rest of the queue") {
            with(it) {
                exercise { native, started, release, runs, session ->
                    val queued = native.send(SendParams(agent, session, "held", delivery = SendDelivery.Queue))
                    holding.await()
                    native.send(SendParams(agent, session, "later", delivery = SendDelivery.Queue))
                    native.stop(session)
                    runs.join(session)
                    val paused = journal.load().single()
                    assertTrue(paused.stopped)
                    assertEquals(listOf("later"), paused.queued.map { m -> m.params.text })
                    assertTrue(withTimeoutOrNull(300) { started.receive() } == null)
                    native.send(SendParams(agent, session, "resume"))
                    assertEquals("resume", started.receive())
                    release.send(Unit)
                    assertEquals("later", started.receive())
                    release.send(Unit)
                    withTimeout(5_000) { while (entries(session).filterIsInstance<SessionEntry.RunEnded>().size < 3) delay(10) }
                    assertTrue(withTimeoutOrNull(300) { started.receive() } == null)
                    val log = entries(session)
                    val ids = log.filterIsInstance<SessionEntry.RunStarted>().map { it.runId }
                    assertEquals(3, ids.distinct().size)
                    assertEquals(queued.runId.value, ids.first())
                    assertEquals(listOf(RunEndOutcome.Cancelled, RunEndOutcome.Completed, RunEndOutcome.Completed), log.filterIsInstance<SessionEntry.RunEnded>().map { it.outcome })
                    assertEquals(listOf(queued.runId.value), log.filterIsInstance<SessionEntry.UserMessage>().filter { it.text == "held" }.map { it.submissionId })
                    assertEquals(emptyList(), journal.load())
                }
            }
        }

        test("shutdown while a queued run is set up keeps its message for one delivery after a restart") {
            with(it) {
                // Like SubAgents, which notes children it stopped while their parent's run is cancelled.
                observers.register(object : RunObserver {
                    override suspend fun cancelled(session: SessionId) { log.append(agent, session, SessionEntry.Notice("child-stopped", "sub_agent_stopped", "Stopped")) }
                })
                exercise { native, started, release, runs, session ->
                    val params = SendParams(agent, session, "held", submissionId = "shutdown", delivery = SendDelivery.Queue)
                    val queued = native.send(params)
                    holding.await()
                    assertEquals(queued.runId.value, receipt(params)?.consumption?.runId)
                    native.close()
                    runs.stopAll()
                    runs.join(session)
                    val record = journal.load().single()
                    assertEquals(listOf(InboxMessage(queued.runId.value, record.queued.single().params, "User")), record.queued)
                    assertFalse(record.stopped)
                    assertNull(receipt(params)?.consumption)
                    assertFalse(settled(entries(session), queued.runId.value))
                    assertEquals(RunEndOutcome.Cancelled, entries(session).filterIsInstance<SessionEntry.RunEnded>().single().outcome)
                    assertEquals(listOf("child-stopped"), entries(session).filterIsInstance<SessionEntry.Notice>().map { n -> n.id })
                    restarted().recover(record, entries(session))
                    assertEquals("held", started.receive())
                    assertNotEquals(queued.runId.value, assertNotNull(receipt(params)?.consumption).runId)
                    release.send(Unit)
                    // Joining waits for the run's cleanup, which acks its claim; with the inbox empty nothing is left to deliver.
                    restartedRuns.join(session)
                    assertEquals(2, entries(session).count { e -> e is SessionEntry.RunEnded })
                    assertEquals(emptyList(), journal.load())
                    assertTrue(started.tryReceive().isFailure)
                    assertEquals(listOf(queued.runId.value), entries(session).filterIsInstance<SessionEntry.UserMessage>().map { m -> m.submissionId })
                }
            }
        }

        test("an explicit turn in a quarantined Session delivers none of its stored messages") {
            with(it) {
                exercise { native, started, release, _, session ->
                    val record = InboxRecord(agent, session, listOf(InboxMessage("stored", SendParams(agent, session, "stored"), "User")), stopped = true)
                    journal.save(record)
                    native.restore(record, emptyList())
                    native.quarantine(session)
                    native.send(SendParams(agent, session, "hello"))
                    assertEquals("hello", started.receive())
                    release.send(Unit)
                    assertTrue(withTimeoutOrNull(300) { started.receive() } == null)
                    assertEquals(listOf(record), journal.load())
                }
            }
        }

        test("a journal that keeps failing slows delivery down but delivers once it recovers, without a new send") {
            with(it) {
                retry = DeliveryRetry(first = 5, cap = 10, slow = 200, failures = 2)
                exercise { native, started, release, _, session ->
                    native.send(SendParams(agent, session, "first"))
                    started.receive()
                    native.send(SendParams(agent, session, "waiting", delivery = SendDelivery.Queue))
                    failing = true
                    release.send(Unit)
                    withTimeout(5_000) { while (entries(session).none { it is SessionEntry.Notice && it.code == "warning" }) delay(10) }
                    failing = false
                    assertEquals("waiting", started.receive())
                    release.send(Unit)
                }
            }
        }

        test("a claim whose put-back couldn't be journalled is delivered once the journal recovers, without a new send") {
            with(it) {
                managed = true
                ready = false
                retry = DeliveryRetry(first = 5, cap = 10, slow = 200, failures = 100)
                failsFor = { r -> r.queued.any { !it.claimed } }
                exercise { native, started, release, runs, session ->
                    native.recover(InboxRecord(agent, session, listOf(InboxMessage("later", SendParams(agent, session, "later"), "User"))), emptyList())
                    withTimeout(5_000) { while (failed < 3) delay(10) }
                    assertTrue(journal.load().single().queued.single().claimed)
                    ready = true
                    failsFor = { false }
                    assertEquals("later", started.receive())
                    release.send(Unit)
                    runs.join(session)
                    withTimeout(5_000) { while (journal.load().isNotEmpty()) delay(10) }
                }
            }
        }

        test("a new send cuts a slow retry's wait short") {
            with(it) {
                retry = DeliveryRetry(first = 5, cap = 10, slow = 60_000, failures = 2)
                exercise { native, started, release, _, session ->
                    native.send(SendParams(agent, session, "first"))
                    started.receive()
                    native.send(SendParams(agent, session, "waiting", delivery = SendDelivery.Queue))
                    failing = true
                    release.send(Unit)
                    withTimeout(5_000) { while (entries(session).none { it is SessionEntry.Notice && it.code == "warning" }) delay(10) }
                    failing = false
                    native.send(SendParams(agent, session, "next", delivery = SendDelivery.Queue))
                    assertEquals("waiting", started.receive())
                    release.send(Unit)
                    assertEquals("next", started.receive())
                    release.send(Unit)
                }
            }
        }

        test("a Stop whose pause can't be journalled still stops the run and pauses until a restart") {
            with(it) {
                exercise { native, started, _, runs, session ->
                    native.send(SendParams(agent, session, "first"))
                    started.receive()
                    native.send(SendParams(agent, session, "waiting", delivery = SendDelivery.Queue))
                    failing = true
                    native.stop(session)
                    runs.join(session)
                    assertFalse(runs.isActive(session))
                    failing = false
                    assertTrue(withTimeoutOrNull(300) { started.receive() } == null)
                    assertFalse(journal.load().single().stopped)
                }
            }
        }

        test("steering reaches a running quarantined Session") {
            with(it) {
                exercise { native, started, release, runs, session ->
                    native.restore(InboxRecord(agent, session, listOf(InboxMessage("stored", SendParams(agent, session, "stored"), "User")), stopped = true), emptyList())
                    native.quarantine(session)
                    native.send(SendParams(agent, session, "first"))
                    started.receive()
                    native.send(SendParams(agent, session, "adjust", delivery = SendDelivery.Steer))
                    release.send(Unit)
                    runs.join(session)
                    assertTrue(entries(session).any { it is SessionEntry.UserMessage && it.text == "adjust" })
                    assertTrue(withTimeoutOrNull(300) { started.receive() } == null)
                }
            }
        }

        test("failure still advances the queue") {
            with(it) {
                exercise { native, started, release, _, session ->
                    native.send(SendParams(agent, session, "fail"))
                    started.receive()
                    native.send(SendParams(agent, session, "next", delivery = SendDelivery.Queue))
                    release.send(Unit)
                    assertEquals("next", started.receive())
                    release.send(Unit)
                }
            }
        }

        test("a Stop and a report take no lane, so neither waits on a Session whose lane is held") {
            with(it) {
                exercise { native, _, _, runs, session ->
                    val held = CompletableDeferred<Unit>()
                    val lane = launch { runs.runner(session).exclusive { held.await() } }
                    yield()
                    withTimeout(2_000) {
                        native.stop(session)
                        native.report(agent, session, { null }) { _, _ -> false }
                    }
                    held.complete(Unit)
                    lane.join()
                }
            }
        }

        test("a report that arrives after its Session was deleted creates no runner and journals nothing") {
            with(it) {
                exercise { native, _, _, runs, session ->
                    native.forget(agent, session)
                    val saves = mutableListOf<SessionId>()
                    saving = { record -> saves += record.sessionId }
                    native.report(agent, session, { null }) { _, _ -> false }
                    native.stop(session)
                    assertNull(runs.runnerOrNull(session))
                    assertTrue(saves.isEmpty() && journal.load().none { record -> record.sessionId == session })
                    assertFails { native.send(SendParams(agent, session, "late")) }
                    assertNull(runs.runnerOrNull(session))
                }
            }
        }

        test("a Stop that lands between a turn's resume and its admission refuses the send instead of running it") {
            with(it) {
                exercise { native, started, _, runs, session ->
                    native.send(SendParams(agent, session, "first"))
                    started.receive()
                    native.send(SendParams(agent, session, "waiting", delivery = SendDelivery.Queue))
                    native.stop(session)
                    runs.join(session)
                    var stopped = false
                    saving = { record -> if (record.sessionId == session && !stopped) { stopped = true; runs.stop(session) } }
                    assertFailsWith<ServerException> { native.send(SendParams(agent, session, "raced")) }
                    assertTrue(stopped)
                    assertTrue(started.tryReceive().isFailure)
                    assertFalse(runs.isActive(session))
                    assertEquals(listOf("first"), entries(session).filterIsInstance<SessionEntry.UserMessage>().map { message -> message.text })
                }
            }
        }
    }
}
