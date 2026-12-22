@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.harness.acp

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.session.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

private class LaneRecording : ExecutionSink {
    val events = mutableListOf<AgentEvent>()
    override suspend fun publish(event: AgentEvent) { events += event }
    override suspend fun commit(entries: List<SessionEntry>) {}
}

private fun raw(json: String) = ProtocolJson.parseToJsonElement(json).jsonObject

private const val RUNNING = """{"sessionUpdate":"state_update","state":"running"}"""
private const val MESSAGE = """{"sessionUpdate":"agent_message_chunk","messageId":"m","content":{"type":"text","text":"hi"}}"""
private const val IDLE = """{"sessionUpdate":"state_update","state":"idle","stopReason":"end_turn"}"""

private class Rig(val sink: LaneRecording, val lane: AcpLane, val reducer: AcpReducer, val seen: MutableList<HarnessEvent>, val state: ExecutionState) {
    val terminals get() = seen.filterIsInstance<HarnessEvent.TurnTerminal>()
    val starts get() = seen.filterIsInstance<HarnessEvent.TurnStarted>().map { it.runId }
}

private fun TestScope.rig(emit: suspend (HarnessEvent, MutableList<HarnessEvent>) -> Unit = { event, seen -> seen += event }): Rig {
    val seen = mutableListOf<HarnessEvent>()
    val sink = LaneRecording()
    val lane = AcpLane { emit(it, seen) }.also { it.start(backgroundScope) }
    val state = ExecutionState(SessionId("s"), generation = "g", sink = sink)
    return Rig(sink, lane, AcpReducer(state, lane), seen, state)
}

val AcpLaneTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a submitted turn reaches the lane under the requested id while the sink keeps the reducer's", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.submitted(RunId("requested"))
            rig.reducer.update(raw(MESSAGE))
            rig.lane.release()
            rig.reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(HarnessEvent.TurnStarted(RunId("requested"), RunId("g:1")), rig.seen.first())
            assertEquals(listOf(HarnessEvent.TurnTerminal(RunId("requested"), RunEndOutcome.Completed)), rig.terminals)
            assertTrue(rig.sink.events.none { it is AgentEvent.RunStarted || it is AgentEvent.RunFinished })
            assertTrue(rig.seen.filterIsInstance<HarnessEvent.Output>().none { it.event is AgentEvent.RunStarted || it.event is AgentEvent.RunFinished })
            assertEquals(1, rig.seen.count { it is HarnessEvent.Commit })
        }
    }

    test("a turn the harness starts is reported without a requested id and ends under the reducer's", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(HarnessEvent.TurnStarted(null, RunId("g:1")), rig.seen.first())
            assertEquals(listOf(RunId("g:1")), rig.terminals.map { it.runId })
        }
    }

    test("a write between turns reaches the lane as the Session's and one during a turn as the run's, neither written", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            val between = SessionEntry.Notice("n1", "harness_call_denied", "between")
            val during = SessionEntry.Notice("n2", "harness_call_denied", "during")
            rig.reducer.notice(listOf(between))
            rig.reducer.update(raw(RUNNING))
            rig.reducer.notice(listOf(during))
            rig.reducer.update(raw(IDLE))
            runCurrent()
            val commits = rig.seen.filterIsInstance<HarnessEvent.Commit>()
            assertEquals(HarnessEvent.Commit(null, listOf(between), written = false), commits.first())
            assertEquals(HarnessEvent.Commit(RunId("g:1"), listOf(during), written = false), commits[1])
            assertEquals(0, rig.seen.indexOf(commits.first()))
        }
    }

    test("a rejected submit leaves the lane silent", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.submitted(RunId("requested"))
            runCurrent()
            assertTrue(rig.reducer.rejected())
            runCurrent()
            assertEquals(emptyList(), rig.seen)
        }
    }

    test("a rejected submit leaves nothing for the next turn to send", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.submitted(RunId("requested"))
            assertTrue(rig.reducer.rejected())
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(listOf(null), rig.starts)
            assertEquals(1, rig.terminals.size)
        }
    }

    test("the lane hears of a submitted turn only once it can't be rejected", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.submitted(RunId("requested"))
            runCurrent()
            assertEquals(emptyList(), rig.seen)
            rig.reducer.update(raw(MESSAGE))
            runCurrent()
            assertEquals(HarnessEvent.TurnStarted(RunId("requested"), RunId("g:1")), rig.seen.first())
        }
    }

    test("a failed dispatch releases the held turn", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.submitted(RunId("r"))
            runCurrent()
            assertEquals(emptyList(), rig.seen)
            rig.lane.release()
            runCurrent()
            assertEquals(HarnessEvent.TurnStarted(RunId("r"), RunId("g:1")), rig.seen.first())
        }
    }

    test("a turn the harness ended while a submit set up keeps its own id and the submitted turn gets the requested one", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw(IDLE))
            rig.reducer.submitted(RunId("r"))
            rig.reducer.update(raw(MESSAGE))
            rig.reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(listOf(null, RunId("r")), rig.starts)
            assertEquals(listOf(RunId("g:1"), RunId("r")), rig.terminals.map { it.runId })
        }
    }

    test("rejecting a submitted turn drops only its events", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw(IDLE))
            rig.reducer.submitted(RunId("b"))
            assertTrue(rig.reducer.rejected())
            runCurrent()
            assertEquals(listOf(null), rig.starts)
            assertEquals(listOf(RunId("g:1")), rig.terminals.map { it.runId })
        }
    }

    test("a turn ends the lane once, however many idle updates arrive, and by its stop reason", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw(IDLE))
            rig.reducer.update(raw(IDLE))
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle","stopReason":"cancelled"}"""))
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle","stopReason":"refusal"}"""))
            runCurrent()
            assertEquals(listOf(RunEndOutcome.Completed, RunEndOutcome.Cancelled, RunEndOutcome.Failed("The harness stopped this turn (refusal).")), rig.terminals.map { it.outcome })
        }
    }

    test("a turn stopped before its prompt was written leaves the harness idle, so the next prompt is not refused", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.submitted(RunId("requested"))
            assertEquals(ExecutionPhase.Running, rig.state.snapshot().phase)
            rig.reducer.abandoned(RunId("requested"))
            runCurrent()
            assertEquals(listOf(RunEndOutcome.Cancelled), rig.terminals.map { it.outcome })
            assertEquals(ExecutionPhase.Idle, rig.state.snapshot().phase)
            rig.reducer.submitted(RunId("next"))
            assertEquals(ExecutionPhase.Running, rig.state.snapshot().phase)
        }
    }

    test("a turn stopped before its prompt was written after the runner lost the harness still ends its run", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.submitted(RunId("requested"))
            rig.state.lost()
            rig.reducer.abandoned(RunId("requested"))
            runCurrent()
            assertEquals(listOf(RunEndOutcome.Cancelled), rig.terminals.map { it.outcome })
            assertEquals(ExecutionPhase.Lost, rig.state.snapshot().phase)
        }
    }

    test("a lost connection is reported once and ends no run", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.update(raw(RUNNING))
            rig.reducer.lost {}
            rig.reducer.lost {}
            runCurrent()
            assertEquals(1, rig.seen.count { it is HarnessEvent.Lost })
            assertEquals(emptyList(), rig.terminals)
        }
    }

    test("a lane that fails drops the event and the rest still goes out", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig { event, seen -> if (event is HarnessEvent.TurnStarted) error("lane failed") else seen += event }
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(1, rig.terminals.size)
        }
    }

    test("a lane that cancels its own send drops the event and the rest still goes out", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig { event, seen -> if (event is HarnessEvent.TurnStarted) throw CancellationException("lane") else seen += event }
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(1, rig.terminals.size)
        }
    }

    test("a lane that never returns is released when the lane closes", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            var released = false
            val rig = rig { _, _ -> try { awaitCancellation() } finally { released = true } }
            rig.reducer.update(raw(RUNNING))
            runCurrent()
            rig.lane.close()
            runCurrent()
            assertTrue(released)
        }
    }

    test("a lane that calls back into the reducer from emit doesn't deadlock", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            lateinit var reducer: AcpReducer
            val rig = rig { event, seen -> seen += event; reducer.update(raw(RUNNING)) }
            reducer = rig.reducer
            reducer.update(raw(RUNNING))
            reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(1, rig.terminals.size)
        }
    }

    test("a stop that lands while the sink takes the completion can't split it from the lane's terminal", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val seen = mutableListOf<HarnessEvent>()
            val sink = object : ExecutionSink {
                val events = mutableListOf<AgentEvent>()
                override suspend fun publish(event: AgentEvent) { if (event is AgentEvent.ExecutionPhaseChanged && event.phase == ExecutionPhase.Idle) gate.await(); events += event }
                override suspend fun commit(entries: List<SessionEntry>) {}
            }
            val lane = AcpLane { seen += it }.also { it.start(backgroundScope) }
            val reducer = AcpReducer(ExecutionState(SessionId("s"), generation = "g", sink = sink), lane)
            reducer.update(raw(RUNNING))
            val update = launch { reducer.update(raw(IDLE)) }
            runCurrent()
            update.cancel()
            runCurrent()
            gate.complete(Unit)
            update.join()
            runCurrent()
            assertEquals(1, sink.events.count { it is AgentEvent.ExecutionPhaseChanged && it.phase == ExecutionPhase.Idle })
            assertEquals(1, seen.count { it is HarnessEvent.TurnTerminal })
        }
    }

    test("a sink that cancels after the run finished still ends the lane's run", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val seen = mutableListOf<HarnessEvent>()
            val sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) {
                    if (event is AgentEvent.ExecutionPhaseChanged && event.phase == ExecutionPhase.Idle) throw CancellationException("sink")
                }
                override suspend fun commit(entries: List<SessionEntry>) {}
            }
            val lane = AcpLane { seen += it }.also { it.start(backgroundScope) }
            val reducer = AcpReducer(ExecutionState(SessionId("s"), generation = "g", sink = sink), lane)
            reducer.update(raw(RUNNING))
            assertFailsWith<CancellationException> { reducer.update(raw(IDLE)) }
            runCurrent()
            assertEquals(1, seen.count { it is HarnessEvent.TurnTerminal })
        }
    }

    test("an idle publish that fails after the terminal doesn't end the turn twice", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val seen = mutableListOf<HarnessEvent>()
            var failIdle = true
            val sink = object : ExecutionSink {
                val events = mutableListOf<AgentEvent>()
                override suspend fun publish(event: AgentEvent) {
                    if (event is AgentEvent.ExecutionPhaseChanged && event.phase == ExecutionPhase.Idle && failIdle) { failIdle = false; error("idle failed") }
                    events += event
                }
                override suspend fun commit(entries: List<SessionEntry>) {}
            }
            val lane = AcpLane { seen += it }.also { it.start(backgroundScope) }
            val reducer = AcpReducer(ExecutionState(SessionId("s"), generation = "g", sink = sink), lane)
            reducer.update(raw(RUNNING))
            assertFails { reducer.update(raw(IDLE)) }
            reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(1, seen.count { it is HarnessEvent.TurnTerminal })
            assertTrue(sink.events.none { it is AgentEvent.RunFinished })
        }
    }

    test("a submit while a turn is active is rejected before it can disturb that turn", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.update(raw(RUNNING))
            assertFailsWith<ExecutionRejected> { rig.reducer.submitted(RunId("r")) }
            rig.reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(listOf(null), rig.starts)
            assertEquals(listOf(RunId("g:1")), rig.terminals.map { it.runId })
        }
    }

    test("a collector cancelled while the lane is blocked doesn't strand later events", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val rig = rig { event, seen -> if (event is HarnessEvent.TurnStarted) gate.await(); seen += event }
            val collector = launch { rig.reducer.update(raw(RUNNING)); rig.reducer.update(raw(IDLE)); awaitCancellation() }
            runCurrent()
            collector.cancel()
            runCurrent()
            rig.reducer.lost {}
            gate.complete(Unit)
            runCurrent()
            assertEquals(1, rig.terminals.size)
            assertEquals(1, rig.seen.count { it is HarnessEvent.Lost })
        }
    }

    test("a harness start that lands mid-dispatch survives the busy rejection as its own turn", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.submitted(RunId("r"))
            rig.reducer.update(raw(RUNNING))
            assertTrue(rig.reducer.rejected())
            rig.reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(listOf(null), rig.starts)
            assertEquals(listOf(RunId("g:1")), rig.terminals.map { it.runId })
            assertTrue(rig.seen.none { it is HarnessEvent.Output && it.runId == RunId("r") })
        }
    }

    test("a loss still reaches the lane when the sink throws handling it", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.update(raw(RUNNING))
            assertFails { rig.reducer.lost { error("sink failed") } }
            rig.reducer.lost {}
            runCurrent()
            assertEquals(1, rig.seen.count { it is HarnessEvent.Lost })
        }
    }

    test("closing the lane sends nothing that was still buffered", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val rig = rig { event, seen -> seen += event; if (event is HarnessEvent.TurnStarted) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() } }
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw(MESSAGE))
            rig.reducer.update(raw(IDLE))
            runCurrent()
            rig.lane.close()
            gate.complete(Unit)
            runCurrent()
            assertEquals(1, rig.seen.size)
        }
    }

    test("a refusal after the turn's start went out ends it as failed and the harness's turn goes on as its own", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.submitted(RunId("r"))
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw(MESSAGE))
            runCurrent()
            assertTrue(rig.reducer.rejected())
            rig.reducer.update(raw(MESSAGE))
            rig.reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(listOf(RunId("r"), null), rig.starts)
            assertEquals(listOf(RunId("r") to RunEndOutcome.Failed("rejected"), RunId("g:1") to RunEndOutcome.Completed), rig.terminals.map { it.runId to it.outcome })
            val afterR = rig.seen.drop(rig.seen.indexOfFirst { it is HarnessEvent.TurnTerminal && it.runId == RunId("r") })
            assertTrue(afterR.drop(1).none { it is HarnessEvent.Output && it.runId == RunId("r") })
        }
    }

    test("a prompt without a run id is held and settled like one with", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.submitted()
            runCurrent()
            assertEquals(emptyList(), rig.seen)
            assertTrue(rig.reducer.rejected())
            runCurrent()
            assertEquals(emptyList(), rig.seen)
            rig.reducer.submitted()
            rig.reducer.update(raw(RUNNING))
            assertTrue(rig.reducer.rejected())
            rig.reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(listOf(null), rig.starts)
            assertEquals(listOf(RunId("g:2")), rig.terminals.map { it.runId })
        }
    }

    test("nothing reaches the lane after a turn's terminal", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.update(raw(RUNNING))
            rig.reducer.update(raw(MESSAGE))
            rig.reducer.update(raw(IDLE))
            runCurrent()
            val end = rig.seen.indexOfFirst { it is HarnessEvent.TurnTerminal }
            assertEquals(rig.seen.lastIndex, end)
        }
    }

    test("a harness turn continued after an id-less refusal ends under its own lane id", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            rig.reducer.submitted()
            rig.reducer.update(raw(MESSAGE))
            runCurrent()
            assertTrue(rig.reducer.rejected())
            rig.reducer.update(raw(IDLE))
            runCurrent()
            val ids = rig.terminals.map { it.runId }
            assertEquals(2, ids.size)
            assertEquals(2, ids.toSet().size)
            assertEquals(2, rig.starts.size)
        }
    }

    test("a late refusal leaves a turn that started since to end on its own", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            val dispatch = rig.reducer.submitted(RunId("r"))
            rig.reducer.update(raw(MESSAGE))
            rig.reducer.update(raw(IDLE))
            rig.reducer.update(raw(RUNNING))
            assertTrue(rig.reducer.rejected(dispatch))
            rig.reducer.update(raw(IDLE))
            runCurrent()
            assertEquals(listOf(RunId("r"), RunId("g:2")), rig.terminals.map { it.runId })
            assertEquals(listOf(RunEndOutcome.Completed, RunEndOutcome.Completed), rig.terminals.map { it.outcome })
        }
    }

    test("a refusal that arrives while idle is only reported", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val rig = rig()
            val dispatch = rig.reducer.submitted(RunId("r"))
            rig.reducer.update(raw(MESSAGE))
            rig.reducer.update(raw(IDLE))
            assertTrue(rig.reducer.rejected(dispatch))
            runCurrent()
            assertEquals(listOf(RunId("r")), rig.terminals.map { it.runId })
        }
    }
}
