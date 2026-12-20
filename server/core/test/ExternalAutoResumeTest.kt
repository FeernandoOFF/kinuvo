@file:RealTime

package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.execution.DeliveryRetry
import kinuvo.server.execution.ExecutionRegistry
import kinuvo.server.execution.ExternalExecution
import kinuvo.testing.RealTime
import kinuvo.testing.harness.scriptedModel
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private class AutoResumeFixture(val scope: CoroutineScope, val agent: AgentId = AgentId("a")) {
    val prompts = Channel<String>(Channel.UNLIMITED)
    private val counting = Mutex()
    var opens = 0; private set
    private var inFlight = 0
    var peak = 0; private set
    var failures = 0
    var recording = false
    @Volatile var dropping = false
    @Volatile var unproven = false
    var ready: suspend () -> Unit = {}
    val opened = Channel<Unit>(Channel.UNLIMITED)
    var gate: CompletableDeferred<Unit>? = null
    val entered = Channel<Unit>(Channel.UNLIMITED)
    val attempts = mutableListOf<TimeSource.Monotonic.ValueTimeMark>()

    val factory = object : ExecutionFactory {
        override fun gates(config: HarnessConnection, mode: String?) =
            if (unproven) HarnessGates.Unproven else HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
            val waiting = gate
            counting.withLock { opens++; inFlight++; peak = maxOf(peak, inFlight); if (recording) { attempts += TimeSource.Monotonic.markNow(); opened.send(Unit) } }
            try {
                if (waiting != null) { entered.send(Unit); waiting.await() }
                if (counting.withLock { failures.also { if (it > 0) failures-- } } > 0) error("Harness did not start")
            } finally { counting.withLock { inFlight-- } }
            state.reference("native-1")
            return object : ExecutionSession {
                override val capabilities = ExecutionCapabilities(cancel = true)
                override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                    prompts.send(input.text)
                    scope.launch { state.boundSink().publish(AgentEvent.RunFinished(requireNotNull(input.runId))) }
                    return ExecutionAcceptance()
                }
                override suspend fun cancel() {}
                override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
            }
        }
    }

    suspend fun registry() = ExecutionRegistry().also {
        it.save(HarnessConnection("c", "ACP", ExecutionConnection.Acp(listOf("mock"))))
        it.register(AgentRegistration(agent, "Agent", "c", cwd = "/tmp"))
    }
}

private class Wired(val fixture: ExternalFixture, val external: ExternalExecution, val agent: AgentId) {
    suspend fun lost(): SessionId = fixture.create(agent).id.also { fixture.discard(it) }
    suspend fun queue(id: SessionId, text: String) =
        external.send(SendParams(agent, id, text, delivery = SendDelivery.Queue), Runs.Kind.User) { _, write -> write() }
}

private fun exercise(retry: DeliveryRetry = DeliveryRetry(), cap: Int = 4, test: suspend CoroutineScope.(AutoResumeFixture, Wired) -> Unit): Unit = runBlocking {
    withTimeout(15_000) {
        val runtimes = RuntimeFixture()
        val runtime = runtimes.runtime(scriptedModel { _, _ -> emptyFlow() })
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
        val auto = AutoResumeFixture(scope)
        val observers = RunObservers()
        val fixture = ExternalFixture(auto.registry(), auto.factory, scope, runtime.log, testExecutionRecovery(), observers = observers, readinessChanged = { auto.ready() })
        val external = ExternalExecution(runtime, fixture.bindings, fixture.runs, fixture.turns, cap) { agent -> fixture.create(agent) }.also { it.retry = retry }
        observers.register(external.observer)
        try { test(auto, Wired(fixture, external, auto.agent)) }
        finally { scope.cancel(); scope.coroutineContext.job.join(); runtime.close() }
    }
}

val ExternalAutoResumeTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a Lost Session with queued input resumes once from its delivery step and delivers the queue") {
        exercise { auto, wired ->
            val id = wired.lost()
            val created = auto.opens
            wired.queue(id, "first")
            wired.queue(id, "second")
            assertEquals("first", auto.prompts.receive())
            assertEquals("second", auto.prompts.receive())
            assertEquals(created + 1, auto.opens)
            assertFalse(wired.fixture.record(id).lost)
        }
    }

    test("a Lost Session with nothing waiting is not resumed") {
        exercise { auto, wired ->
            val id = wired.lost()
            val created = auto.opens
            assertTrue(wired.fixture.bindings.isResumable(id))
            assertFalse(wired.external.delivery.pending(id))
            wired.external.deliver(id)
            wired.fixture.runs.runner(id).join()
            assertEquals(created, auto.opens)
            assertTrue(wired.fixture.record(id).lost)
        }
    }

    test("an archived, closed or deleted Session never resumes by itself") {
        exercise { auto, wired ->
            val archived = wired.lost()
            val closed = wired.fixture.create(auto.agent).id.also { wired.fixture.closeExecution(it) }
            val deleted = wired.lost()
            val created = auto.opens
            wired.fixture.delete(auto.agent, deleted)
            assertFalse(wired.fixture.bindings.isResumable(deleted))
            assertFalse(wired.fixture.bindings.isResumable(closed))
            wired.fixture.bindings.archive(auto.agent)
            assertFalse(wired.fixture.bindings.isResumable(archived))
            wired.queue(archived, "waits")
            wired.queue(closed, "waits")
            assertFalse(wired.external.delivery.pending(archived))
            assertFalse(wired.external.delivery.pending(closed))
            wired.external.deliver(archived)
            wired.external.deliver(closed)
            assertEquals(created, auto.opens)
            assertTrue(auto.prompts.tryReceive().isFailure)
            assertTrue(wired.fixture.record(archived).lost)
        }
    }

    test("a failed resume backs off and the queue is delivered once a resume works") {
        exercise(DeliveryRetry(first = 40, cap = 80, slow = 80, failures = 100)) { auto, wired ->
            val id = wired.lost()
            val created = auto.opens
            auto.failures = 2
            auto.recording = true
            wired.queue(id, "waiting")
            assertEquals("waiting", auto.prompts.receive())
            assertEquals(created + 3, auto.opens)
            val (first, second, third) = auto.attempts
            assertTrue(second - first >= 40.milliseconds)
            assertTrue(third - second >= 80.milliseconds)
            assertEquals(1, wired.fixture.log.entries(auto.agent, id).count { it is SessionEntry.Notice && it.code == "history_gap" })
        }
    }

    test("no more Lost Sessions resume at once than the cap, and all of them do in the end") {
        exercise(cap = 2) { auto, wired ->
            val sessions = List(5) { wired.lost() }
            val created = auto.opens
            val gate = CompletableDeferred<Unit>().also { auto.gate = it }
            sessions.forEach { wired.queue(it, "hello") }
            auto.entered.receive(); auto.entered.receive()
            gate.complete(Unit)
            repeat(sessions.size) { assertEquals("hello", auto.prompts.receive()) }
            assertEquals(created + sessions.size, auto.opens)
            assertEquals(2, auto.peak)
        }
    }

    test("a resume that works but whose harness is lost before delivery backs off before the next one") {
        exercise(DeliveryRetry(first = 40, cap = 80, slow = 80, failures = 100)) { auto, wired ->
            val id = wired.lost()
            auto.dropping = true
            auto.recording = true
            auto.ready = { if (auto.dropping) wired.fixture.discard(id) }
            wired.queue(id, "waiting")
            repeat(3) { withTimeout(3_000) { auto.opened.receive() } }
            val (first, second, third) = auto.attempts
            assertTrue(second - first >= 40.milliseconds)
            assertTrue(third - second >= 80.milliseconds)
            auto.dropping = false
            assertEquals("waiting", auto.prompts.receive())
        }
    }

    test("a send to a Session whose auto-resume a Policy refused resumes it once the refusal is fixed") {
        exercise { auto, wired ->
            val id = wired.lost()
            auto.unproven = true
            wired.queue(id, "waiting")
            withTimeout(3_000) { while (wired.fixture.bindings.isResumable(id)) delay(10) }
            auto.unproven = false
            wired.external.send(SendParams(auto.agent, id, "hello", delivery = SendDelivery.QueueIfBusy), Runs.Kind.User) { _, write -> write() }
            assertEquals(setOf("waiting", "hello"), setOf(auto.prompts.receive(), auto.prompts.receive()))
            assertFalse(wired.fixture.record(id).lost)
        }
    }
}
