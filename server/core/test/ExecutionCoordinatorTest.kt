@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.server

import kinuvo.testing.fixedSources
import kinuvo.testing.testClock

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import arrow.core.raise.context.either
import kinuvo.harness.*
import kinuvo.server.store.Store
import kinuvo.server.execution.*
import kinuvo.protocol.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.CapabilityState
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.tool.ToolNames
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.io.files.Path
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

private suspend fun newRecovery(): ExecutionRecoveryStore = RoomExecutionRecoveryStore(inMemoryDatabase(Path("unused")))

private class ExecutionCoordinatorTestFixture {
    suspend fun registry() = ExecutionRegistry().also {
        it.save(HarnessConnection("c", "ACP", ExecutionConnection.Acp(listOf("mock"))))
        it.register(AgentRegistration(AgentId("a"), "Agent", "c", cwd = "/tmp"))
    }
}

val ExecutionCoordinatorTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ExecutionCoordinatorTestFixture() } asContextForEach {
        test("new session uses last negotiated attachment types", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val registry = registry()
                    val coordinator = ExecutionCoordinator(registry, null, backgroundScope, SessionLog(TestHome(fixedSources()).store, clock = testClock), newRecovery())
                    val agent = AgentId("a")
                    val readiness = ExecutionReadiness(true, true)
                    val server = ServerCapabilities("server")
                    assertEquals(emptyMap(), coordinator.capabilities(agent, null, readiness, server, 0).attachments)
                    registry.negotiated("c", ExecutionCapabilities(supportedMimeTypes = setOf("image/png", "text/plain")))
                    assertEquals(
                        mapOf("image/png" to CapabilityState(), "text/plain" to CapabilityState()),
                        coordinator.capabilities(agent, null, readiness, server, 0).attachments,
                    )
                }
            }
        }

        suspend fun ExecutionCoordinatorTestFixture.stuckTurn(endsItself: Boolean, check: suspend (SessionLog, ExecutionCoordinator, AgentId, SessionId, CompletableDeferred<Unit>) -> Unit) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val log = SessionLog(TestHome(fixedSources()).store, clock = testClock)
                val factory = object : ExecutionFactory {
                    override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                        state.reference("native-1")
                        return object : ExecutionSession {
                            override val capabilities = ExecutionCapabilities(cancel = true)
                            override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                                if (endsItself) scope.launch {
                                    state.boundSink().publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
                                    state.update(ExecutionPhase.Idle, "end_turn")
                                }
                                return ExecutionAcceptance()
                            }
                            override suspend fun cancel() {}
                            override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                        }
                    }
                }
                val stuck = CompletableDeferred<Unit>()
                val coordinator = ExecutionCoordinator(registry(), factory, scope, log, newRecovery(), observers = RunObservers().apply { register(object : RunObserver {
                    override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) = stuck.await()
                }) })
                coordinator.drainTimeout = 200.milliseconds
                val agent = AgentId("a")
                val id = coordinator.send(SendParams(agent, null, "Go")).sessionId
                withTimeout(5_000) { while (log.entries(agent, id).none { it is SessionEntry.RunStarted } || !coordinator.isActive(id)) delay(10) }
                delay(100)
                check(log, coordinator, agent, id, stuck)
            } finally { scope.cancel() }
        }

        fun finishingFactory(prompts: MutableList<String> = mutableListOf()) = object : ExecutionFactory {

            override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
            override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                state.reference("native-1")
                return object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities(cancel = true)
                    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                        prompts += input.text
                        scope.launch {
                            state.boundSink().publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
                            state.update(ExecutionPhase.Idle, "end_turn")
                        }
                        return ExecutionAcceptance()
                    }
                    override suspend fun cancel() {}
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
        }

        test("an admitted run goes on when its caller is cancelled while its input is being logged", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val gate = CompletableDeferred<Unit>()
                    val inner = TestHome(fixedSources()).store
                    val store = object : Store by inner {
                        override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>): List<SessionEntry> {
                            if (entries.any { e -> e is SessionEntry.UserMessage }) gate.await()
                            return inner.appendAll(agentId, sessionId, entries)
                        }
                    }
                    val log = SessionLog(store, clock = testClock)
                    val prompts = mutableListOf<String>()
                    val coordinator = ExecutionCoordinator(registry(), finishingFactory(prompts), backgroundScope, log, newRecovery())
                    val agent = AgentId("a")
                    val id = coordinator.create(agent).id
                    val caller = launch { coordinator.send(SendParams(agent, id, "Go")) }
                    runCurrent()
                    assertTrue(coordinator.isActive(id))
                    caller.cancel()
                    runCurrent()
                    gate.complete(Unit)
                    advanceUntilIdle()
                    coordinator.join(id)
                    assertEquals(listOf("Go"), prompts)
                    val entries = log.entries(agent, id)
                    assertEquals(listOf("go"), entries.filterIsInstance<SessionEntry.UserMessage>().map { m -> m.text.lowercase() })
                    assertEquals(RunEndOutcome.Completed, entries.filterIsInstance<SessionEntry.RunEnded>().single().outcome)
                    assertEquals(1, entries.filterIsInstance<SessionEntry.RunStarted>().size)
                    assertFalse(coordinator.isActive(id))
                }
            }
        }

        test("a caller cancelled before its input is logged leaves nothing registered", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val log = SessionLog(TestHome(fixedSources()).store, clock = testClock)
                    val gate = CompletableDeferred<Unit>()
                    val prompts = mutableListOf<String>()
                    val observers = RunObservers().apply { register(object : RunObserver {
                        override suspend fun started(agent: AgentId, session: SessionId, kind: Runs.Kind) = gate.await()
                    }) }
                    val coordinator = ExecutionCoordinator(registry(), finishingFactory(prompts), backgroundScope, log, newRecovery(), observers = observers)
                    val agent = AgentId("a")
                    val id = coordinator.create(agent).id
                    val caller = launch { coordinator.send(SendParams(agent, id, "Go")) }
                    runCurrent()
                    assertTrue(coordinator.isActive(id))
                    caller.cancel()
                    runCurrent()
                    assertFalse(coordinator.isActive(id))
                    assertTrue(prompts.isEmpty())
                    assertTrue(log.entries(agent, id).none { e -> e is SessionEntry.UserMessage || e is SessionEntry.RunStarted })
                    gate.complete(Unit)
                    coordinator.send(SendParams(agent, id, "Again"))
                    advanceUntilIdle()
                    coordinator.join(id)
                    assertEquals(listOf("Again"), prompts)
                }
            }
        }

        test("a caller cancelled after its run began holds the turn until the rollback's terminal event is out", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var publishing: CompletableDeferred<Unit>? = null
                    val inner = TestHome(fixedSources()).store
                    val store = object : Store by inner {
                        override suspend fun entryCount(agentId: AgentId, sessionId: SessionId): Int {
                            publishing?.await()
                            return inner.entryCount(agentId, sessionId)
                        }
                    }
                    val log = SessionLog(store, clock = testClock)
                    val phases = mutableListOf<ExecutionPhase>()
                    log.onEvent { _, _, event -> if (event is AgentEvent.ExecutionPhaseChanged) phases += event.phase }
                    val ended = CompletableDeferred<Unit>()
                    val observers = RunObservers().apply { register(object : RunObserver {
                        override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) = ended.await()
                    }) }
                    val prompts = mutableListOf<String>()
                    val coordinator = ExecutionCoordinator(registry(), finishingFactory(prompts), backgroundScope, log, newRecovery(), observers = observers)
                    val agent = AgentId("a")
                    val id = coordinator.create(agent).id
                    phases.clear()
                    publishing = CompletableDeferred()
                    val caller = launch { coordinator.send(SendParams(agent, id, "Go")) }
                    runCurrent()
                    caller.cancel()
                    runCurrent()
                    publishing.complete(Unit)
                    val again = launch { coordinator.send(SendParams(agent, id, "Again")) }
                    runCurrent()
                    assertTrue(prompts.isEmpty())
                    assertTrue(coordinator.isActive(id))
                    ended.complete(Unit)
                    again.join()
                    advanceUntilIdle()
                    coordinator.join(id)
                    assertEquals(listOf("Again"), prompts)
                    assertEquals(listOf(ExecutionPhase.Idle, ExecutionPhase.Running, ExecutionPhase.Idle), phases)
                }
            }
        }

        test("a turn that ended keeps its outcome when only its onFinish is slow") {
            with(it) {
                stuckTurn(endsItself = true) { log, coordinator, agent, id, stuck ->
                    coordinator.closeExecution(id)
                    stuck.complete(Unit)
                    delay(200)
                    val ended = log.entries(agent, id).filterIsInstance<SessionEntry.RunEnded>().single()
                    assertEquals(listOf<Any?>(RunEndOutcome.Completed, "native-1"), listOf(ended.outcome, ended.nativeRef))
                    assertFalse(coordinator.isActive(id))
                }
            }
        }

        test("a turn whose terminal event never comes is sealed as interrupted once when its execution closes") {
            with(it) {
                stuckTurn(endsItself = false) { log, coordinator, agent, id, _ ->
                    val phases = mutableListOf<ExecutionPhase>()
                    log.onEvent { _, _, event -> if (event is AgentEvent.ExecutionPhaseChanged) synchronized(phases) { phases += event.phase } }
                    coordinator.dropsTerminal = { true }
                    coordinator.closeExecution(id)
                    val ended = log.entries(agent, id).filterIsInstance<SessionEntry.RunEnded>().single()
                    assertEquals(listOf<Any?>(RunEndOutcome.Failed("interrupted"), "native-1"), listOf(ended.outcome, ended.nativeRef))
                    assertEquals(listOf(ExecutionPhase.Lost), synchronized(phases) { phases.toList() })
                    assertFalse(coordinator.isActive(id))
                }
            }
        }

        test("failed child open rolls back session and recovery", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val store = TestHome(fixedSources()).store
                    val log = SessionLog(store, clock = testClock)
                    val recovery = newRecovery()
                    val agent = AgentId("a")
                    val parent = log.createSession(AgentId("parent"), "")
                    val factory = object : ExecutionFactory {
                        override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                            assertEquals(state.sessionId, recovery.load().single().sessionId)
                            state.reference("allocated")
                            error("Open failed")
                        }
                    }
                    val coordinator = ExecutionCoordinator(registry(), factory, backgroundScope, log, recovery)
                    log.onDelete = { _, id -> assertFalse(coordinator.owns(id)) }
                    val error = assertFailsWith<IllegalStateException> {
                        coordinator.create(agent, SessionParent(parent.agentId, parent.id, ToolCallId("spawn"), 1))
                    }
                    assertEquals("Open failed", error.message)
                    assertTrue(store.sessions(agent).isEmpty())
                    assertTrue(recovery.load().isEmpty())
                    assertEquals(parent.id, log.session(parent.agentId, parent.id).id)
                }
            }
        }

        test("failed recovery writes still close and remove external child", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val store = TestHome(fixedSources()).store
                    val log = SessionLog(store, clock = testClock)
                    val backing = newRecovery()
                    val recovery = object : ExecutionRecoveryStore by backing {
                        override suspend fun save(record: ExecutionRecovery) {
                            check(!record.support.cancel && !record.lost) { "Recovery write failed" }
                            backing.save(record)
                        }
                    }
                    val agent = AgentId("a")
                    val parent = log.createSession(AgentId("parent"), "")
                    var opened: SessionId? = null
                    var closed = false
                    val factory = object : ExecutionFactory {
                        override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                            opened = state.sessionId
                            return object : ExecutionSession {
                                override val capabilities = ExecutionCapabilities(cancel = true)
                                override suspend fun prompt(input: ExecutionInput) = ExecutionAcceptance()
                                override suspend fun cancel() {}
                                override suspend fun close() { closed = true }
                                override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                            }
                        }
                    }
                    val coordinator = ExecutionCoordinator(registry(), factory, backgroundScope, log, recovery)
                    log.onDelete = { _, deleted -> assertFalse(coordinator.owns(deleted)) }
                    val failure = assertFailsWith<IllegalStateException> {
                        coordinator.create(agent, SessionParent(parent.agentId, parent.id, ToolCallId("spawn"), 1))
                    }
                    assertEquals("Recovery write failed", failure.message)
                    assertTrue(closed)
                    assertFalse(coordinator.owns(assertNotNull(opened)))
                    assertTrue(store.sessions(agent).isEmpty())
                    assertTrue(recovery.load().isEmpty())
                }
            }
        }

        test("stop before submission restores wake and clears the unsent submission", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val agent = AgentId("a")
                    val log = SessionLog(TestHome(fixedSources()).store, clock = testClock)
                    val started = CompletableDeferred<Unit>()
                    val continueSend = CompletableDeferred<Unit>()
                    val prompts = mutableListOf<String>()
                    val factory = object : ExecutionFactory {
                        override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) =
                            object : ExecutionSession {
                                override val capabilities = ExecutionCapabilities(cancel = true)
                                override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                                    prompts += input.text
                                    return ExecutionAcceptance()
                                }
                                override suspend fun cancel() { error("No prompt was submitted") }
                                override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                            }
                    }
                    val recovery = newRecovery()
                    val coordinator = ExecutionCoordinator(registry(), factory, backgroundScope, log, recovery, observers = RunObservers().apply { register(object : RunObserver {
                        override suspend fun started(agent: AgentId, session: SessionId, kind: Runs.Kind) {
                            started.complete(Unit)
                            continueSend.await()
                        }
                    }) })
                    val id = coordinator.create(agent).id
                    var restored = 0
                    val report = SessionEntry.ToolReport(ToolNames.AGENTS_SPAWN, null, "completion")
                    val sending = launch {
                        coordinator.send(SendParams(agent, id, report.content, submissionId = "wake"), report, onStopped = { restored++ })
                    }
                    started.await()
                    val stopping = launch(start = CoroutineStart.UNDISPATCHED) { coordinator.stop(id) }
                    continueSend.complete(Unit)
                    sending.join()
                    stopping.join()
                    coordinator.join(id)
                    assertEquals(1, restored)
                    assertTrue(prompts.isEmpty())
                    assertTrue(recovery.load().single().submissions.isEmpty())
                    coordinator.send(SendParams(agent, id, "next turn"))
                    assertEquals(listOf("next turn"), prompts)
                }
            }
        }

        test("a delayed Stop retry finishes before the next turn is admitted", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val agent = AgentId("a")
                    val log = SessionLog(TestHome(fixedSources()).store, clock = testClock)
                    val accept = CompletableDeferred<Unit>()
                    val cancelling = CompletableDeferred<Unit>()
                    val continueCancel = CompletableDeferred<Unit>()
                    val prompts = mutableListOf<String>()
                    val cancelled = mutableListOf<String>()
                    var cancellations = 0
                    lateinit var state: ExecutionState
                    val factory = object : ExecutionFactory {
                        override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, execution: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                            state = execution
                            return object : ExecutionSession {
                                override val capabilities = ExecutionCapabilities(cancel = true)
                                override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                                    prompts += input.text
                                    if (input.text == "first") accept.await()
                                    return ExecutionAcceptance()
                                }
                                override suspend fun cancel() {
                                    if (++cancellations == 1) return
                                    cancelling.complete(Unit)
                                    continueCancel.await()
                                    cancelled += prompts.last()
                                }
                                override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                            }
                        }
                    }
                    val coordinator = ExecutionCoordinator(registry(), factory, backgroundScope, log, newRecovery())
                    val id = coordinator.create(agent).id
                    coordinator.send(SendParams(agent, id, "first"))
                    coordinator.stop(id)
                    assertEquals(1, cancellations)
                    accept.complete(Unit)
                    cancelling.await()
                    state.boundSink().publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
                    coordinator.join(id)
                    val next = async { coordinator.send(SendParams(agent, id, "next")) }
                    runCurrent()
                    assertFalse(next.isCompleted)
                    assertEquals(listOf("first"), prompts)
                    continueCancel.complete(Unit)
                    next.await()
                    assertEquals(listOf("first"), cancelled)
                    assertEquals(listOf("first", "next"), prompts)
                    assertEquals(2, cancellations)
                    assertTrue(coordinator.isActive(id))
                    state.boundSink().publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
                    coordinator.join(id)
                }
            }
        }

        test("durable output precedes terminal and submission retry does not resend", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val registry = registry()
                    val log = SessionLog(TestHome(fixedSources()).store, clock = testClock)
                    val recovery = newRecovery()
                    var prompts = 0
                    lateinit var state: ExecutionState
                    val factory = object : ExecutionFactory {
                        override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, execution: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                            state = execution
                            state.reference("source")
                            return object : ExecutionSession {
                                override val capabilities = ExecutionCapabilities(cancel = true)
                                override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { prompts++; return ExecutionAcceptance("accepted") }
                                override suspend fun cancel() {}
                                override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                            }
                        }
                    }
                    val coordinator = ExecutionCoordinator(registry, factory, backgroundScope, log, recovery)
                    val id = coordinator.create(AgentId("a")).id
                    assertFailsWith<IllegalArgumentException> {
                        coordinator.send(SendParams(AgentId("a"), id, "steer", delivery = SendDelivery.Steer))
                    }
                    assertFailsWith<IllegalArgumentException> {
                        coordinator.send(SendParams(AgentId("a"), id, "queue", delivery = SendDelivery.Queue))
                    }
                    coordinator.send(SendParams(AgentId("a"), id, "hello", submissionId = "submission"))
                    runCurrent()
                    coordinator.send(SendParams(AgentId("a"), id, "hello", submissionId = "submission"))
                    assertEquals(1, prompts)
                    assertEquals("accepted", recovery.load().single().submissions["submission"])
                    val sink = state.boundSink()
                    sink.publish(AgentEvent.ExecutionEntryChanged(SessionEntry.AssistantMessage("reply", "reply")))
                    sink.commit(listOf(SessionEntry.AssistantMessage("reply", "reply")))
                    sink.publish(AgentEvent.RunFinished(RunId("run")))
                    sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
                    assertEquals("reply", log.entries(AgentId("a"), id).filterIsInstance<SessionEntry.AssistantMessage>().single().text)
                    assertTrue(recovery.load().single().checkpoint.isEmpty())
                    coordinator.closeExecution(id)
                    assertFailsWith<IllegalStateException> { sink.commit(listOf(SessionEntry.AssistantMessage("late", "late"))) }
                    assertTrue(recovery.load().single().closed)
                }
            }
        }

        test("recovery replays checkpoint once and interrupted draft stays nested", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val log = SessionLog(TestHome(fixedSources()).store, clock = testClock)
                    val complete = log.createSession(AgentId("a"), "").id
                    val incomplete = log.createSession(AgentId("a"), "").id
                    val registry = registry()
                    val storage = newRecovery()
                    val config = registry.configured(AgentId("a"))
                    val registration = requireNotNull(registry.registration(AgentId("a")))
                    val reply = SessionEntry.AssistantMessage("complete", "m")
                    storage.save(ExecutionRecovery(AgentId("a"), complete, config, registration, "one", checkpoint = listOf(reply)))
                    storage.save(ExecutionRecovery(AgentId("a"), incomplete, config, registration, "two", draft = listOf(SessionEntry.AssistantMessage("partial", "draft"))))
                    val coordinator = ExecutionCoordinator(registry, null, backgroundScope, log, storage)
                    coordinator.reload()
                    repeat(2) { coordinator.recover() }
                    assertEquals(listOf(reply), log.entries(AgentId("a"), complete).filterIsInstance<SessionEntry.AssistantMessage>().map { it.copy(writtenAt = null) })
                    assertTrue(log.entries(AgentId("a"), incomplete).filterIsInstance<SessionEntry.AssistantMessage>().isEmpty())
                    assertEquals("partial", (log.entries(AgentId("a"), incomplete).filterIsInstance<SessionEntry.Notice>().single().draft.single() as SessionEntry.AssistantMessage).text)
                    assertEquals(ExecutionPhase.Lost, coordinator.snapshot(complete).phase)
                }
            }
        }

        test("a crash between a run's admission checkpoint and its log write recovers the whole batch once") {
            with(it) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val inner = TestHome(fixedSources()).store
                    var crash = true
                    val store = object : Store by inner {
                        override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>): List<SessionEntry> {
                            if (crash && entries.any { it is SessionEntry.RunStarted }) { crash = false; error("Server died") }
                            return inner.appendAll(agentId, sessionId, entries)
                        }
                    }
                    val log = SessionLog(store, clock = testClock)
                    val storage = newRecovery()
                    val factory = object : ExecutionFactory {
                        override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                            override val capabilities = ExecutionCapabilities()
                            override suspend fun prompt(input: ExecutionInput) = ExecutionAcceptance()
                            override suspend fun cancel() {}
                            override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                        }
                    }
                    val agent = AgentId("a")
                    val registry = registry()
                    val coordinator = ExecutionCoordinator(registry, factory, scope, log, storage)
                    assertFailsWith<IllegalStateException> { coordinator.send(SendParams(agent, null, "Go", submissionId = "sent")) }
                    val id = storage.load().single().sessionId
                    assertTrue(log.entries(agent, id).none { it is SessionEntry.RunStarted || it is SessionEntry.UserMessage })
                    val batch = storage.load().single().admission
                    assertEquals(listOf("RunStarted", "UserMessage"), batch.map { it::class.simpleName })
                    val restarted = ExecutionCoordinator(registry, null, scope, log, storage)
                    restarted.reload()
                    repeat(2) { restarted.recover() }
                    val entries = log.entries(agent, id)
                    val started = entries.filterIsInstance<SessionEntry.RunStarted>().single()
                    assertEquals((batch.first() as SessionEntry.RunStarted).runId, started.runId)
                    assertEquals("sent", entries.filterIsInstance<SessionEntry.UserMessage>().single().submissionId)
                    assertEquals(started.runId, entries.filterIsInstance<SessionEntry.RunEnded>().single().runId)
                    assertTrue(admitted(entries, "sent"))
                    assertTrue(storage.load().single().admission.isEmpty())
                } finally { scope.cancel() }
            }
        }

        test("recovery replays an older record's input checkpoint, and an admission already logged only once", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val log = SessionLog(TestHome(fixedSources()).store, clock = testClock)
                    val agent = AgentId("a")
                    val legacy = log.createSession(agent, "").id
                    val logged = log.createSession(agent, "").id
                    val registry = registry()
                    val storage = newRecovery()
                    val config = registry.configured(agent)
                    val registration = requireNotNull(registry.registration(agent))
                    val batch = listOf(SessionEntry.RunStarted("run", "user", "c"), SessionEntry.UserMessage("Go", submissionId = "sent"))
                    log.appendAll(agent, logged, batch)
                    storage.save(ExecutionRecovery(agent, legacy, config, registration, "one", inputCheckpoint = SessionEntry.UserMessage("Old", submissionId = "old")))
                    storage.save(ExecutionRecovery(agent, logged, config, registration, "two", admission = batch))
                    val coordinator = ExecutionCoordinator(registry, null, backgroundScope, log, storage)
                    coordinator.reload()
                    repeat(2) { coordinator.recover() }
                    assertEquals(listOf("old"), log.entries(agent, legacy).filterIsInstance<SessionEntry.UserMessage>().map { it.submissionId })
                    assertEquals(1, log.entries(agent, logged).count { it is SessionEntry.RunStarted })
                    assertEquals(1, log.entries(agent, logged).count { it is SessionEntry.UserMessage })
                    assertEquals(1, log.entries(agent, logged).count { it is SessionEntry.RunEnded })
                }
            }
        }

        test("late old prompt failure cannot revoke replacement and stop does not wait for acceptance", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val registry = registry()
                    val states = mutableListOf<ExecutionState>()
                    val oldFailure = CompletableDeferred<Unit>()
                    var cancellations = 0
                    var promptStarted = false
                    val factory = object : ExecutionFactory {
                        override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                            states += state
                            state.reference("source")
                            return object : ExecutionSession {
                                override val capabilities = ExecutionCapabilities(resume = true, cancel = true)
                                override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance = withContext(NonCancellable) {
                                    promptStarted = true
                                    oldFailure.await(); error("Late old prompt failure")
                                }
                                override suspend fun cancel() { assertTrue(promptStarted); cancellations++ }
                                override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                            }
                        }
                    }
                    val coordinator = ExecutionCoordinator(registry, factory, backgroundScope, SessionLog(TestHome(fixedSources()).store, clock = testClock), newRecovery())
                    val id = coordinator.create(AgentId("a")).id
                    coordinator.send(SendParams(AgentId("a"), id, "hello", submissionId = "one"))
                    coordinator.stop(id)
                    assertEquals(1, cancellations)
                    assertFalse(oldFailure.isCompleted)
                    states.first().lost()
                    runCurrent()
                    assertNull(either { coordinator.resume(id) }.leftOrNull())
                    oldFailure.complete(Unit)
                    runCurrent()
                    assertEquals(ExecutionPhase.Idle, coordinator.snapshot(id).phase)
                    assertTrue(coordinator.agentInUse(AgentId("a")))
                    coordinator.close()
                }
            }
        }

        test("uncertain wake submission is kept for recovery without retrying", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val agent = AgentId("a")
                    val log = SessionLog(TestHome(fixedSources()).store, clock = testClock)
                    val failPrompt = CompletableDeferred<Unit>()
                    val factory = object : ExecutionFactory {
                        override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) =
                            object : ExecutionSession {
                                override val capabilities = ExecutionCapabilities()
                                override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                                    failPrompt.await()
                                    error("Connection ended without a prompt acknowledgement")
                                }
                                override suspend fun cancel() {}
                                override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                            }
                    }
                    val recovery = newRecovery()
                    val coordinator = ExecutionCoordinator(registry(), factory, backgroundScope, log, recovery)
                    val id = coordinator.create(agent).id
                    var restored = false
                    val report = SessionEntry.ToolReport(ToolNames.AGENTS_SPAWN, null, "completion")
                    coordinator.send(SendParams(agent, id, report.content, submissionId = "wake"), report, onRejected = { restored = true })
                    failPrompt.complete(Unit)
                    runCurrent()
                    assertEquals(ExecutionPhase.Lost, coordinator.snapshot(id).phase)
                    assertFalse(restored)
                    assertEquals(setOf("wake"), recovery.load().single().submissions.keys)
                    assertTrue(recovery.load().single().acceptedSubmissions.isEmpty())
                }
            }
        }

        test("stop cancels untracked harness work and delete settles an unconfirmed turn", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val agent = AgentId("a")
                    val log = SessionLog(TestHome(fixedSources()).store, clock = testClock)
                    lateinit var sink: ExecutionSink
                    var cancellations = 0
                    val factory = object : ExecutionFactory {
                        override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                            sink = state.boundSink()
                            return object : ExecutionSession {
                                override val capabilities = ExecutionCapabilities(cancel = true)
                                override suspend fun prompt(input: ExecutionInput) = ExecutionAcceptance()
                                override suspend fun cancel() { cancellations++ }
                                override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                            }
                        }
                    }
                    val finished = mutableListOf<Pair<Boolean, String?>>()
                    val coordinator = ExecutionCoordinator(registry(), factory, backgroundScope, log, newRecovery(), observers = RunObservers().apply { register(object : RunObserver {
                        override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) { finished += cancelled to error }
                    }) })
                    val id = coordinator.create(agent).id
                    coordinator.stop(id)
                    assertEquals(1, cancellations)

                    sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running))
                    coordinator.stop(id)
                    assertEquals(2, cancellations)
                    sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
                    withTimeout(1_000) { coordinator.join(id) }
                    assertEquals(true to null, finished.single())

                    coordinator.send(SendParams(agent, id, "unconfirmed"))
                    coordinator.stop(id)
                    withTimeout(1_000) { coordinator.delete(agent, id) }
                    assertFalse(coordinator.owns(id))
                    assertEquals(true to "Harness connection lost", finished.last())
                    assertFailsWith<IllegalStateException> { sink.commit(listOf(SessionEntry.AssistantMessage("late"))) }
                }
            }
        }

        test("a Stop that reaches the harness before its prompt does is repeated once the prompt is accepted", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val gate = CompletableDeferred<Unit>()
                    var received = false
                    val cancels = mutableListOf<Boolean>()
                    val factory = object : ExecutionFactory {
                        override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession =
                            object : ExecutionSession {
                                override val capabilities = ExecutionCapabilities(cancel = true)
                                override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { gate.await(); received = true; return ExecutionAcceptance() }
                                override suspend fun cancel() { cancels += received }
                                override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                            }
                    }
                    val coordinator = ExecutionCoordinator(registry(), factory, backgroundScope, SessionLog(TestHome(fixedSources()).store, clock = testClock), newRecovery())
                    val id = coordinator.create(AgentId("a")).id
                    coordinator.send(SendParams(AgentId("a"), id, "slow"))
                    coordinator.stop(id)
                    assertEquals(listOf(false), cancels)
                    gate.complete(Unit)
                    runCurrent()
                    assertEquals(listOf(false, true), cancels)
                }
            }
        }

        test("linked native tools keep their original result") {
            with(it) {
                val result = SessionEntry.ToolResult(ToolCallId("call"), "Read", "contents", isError = false)
                val message = ExecutionMessage("result:4", "tool", "contents", ProtocolJson.encodeToJsonElement(SessionEntry.serializer(), result))
                assertEquals(listOf(result), toolEntries(message))
            }
        }
    }
}
