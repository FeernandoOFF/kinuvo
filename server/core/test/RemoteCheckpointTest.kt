@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.execution.*
import kinuvo.testing.fixedSources
import kinuvo.testing.testClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.io.files.Path
import kotlin.test.*

val RemoteCheckpointTest by testSuite(testConfig = TestConfig.testScope(true)) {
    for (streaming in listOf(false, true)) test(if (streaming) "streamed draft and cursor commit atomically before publication and survive close and restart once"
        else "mapped commits and cursor roll back together and survive reloading together") {
        with(testScope) {
            val database = inMemoryDatabase(Path("unused"))
            try {
                val home = TestHome(fixedSources(), database)
                val log = SessionLog(home.store, clock = testClock)
                val durable = RoomExecutionRecoveryStore(database)
                var fail = false
                val recovery = object : ExecutionRecoveryStore by durable {
                    override suspend fun commitRemote(record: ExecutionRecovery, write: suspend () -> Unit) {
                        durable.commitRemote(record) {
                            write()
                            check(!fail) { "crash between log and cursor" }
                        }
                    }
                }
                val agent = home.agent.id
                val registry = ExecutionRegistry().apply {
                    save(HarnessConnection("remote", "Remote", ExecutionConnection.Remote("link")))
                    register(AgentRegistration(agent, "Agent", "remote", remoteAgentId = "source-agent"))
                }
                lateinit var receiving: ExecutionState
                var submitted: ExecutionInput? = null
                val factory = object : ExecutionFactory {
                    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                        receiving = state
                        state.reference("source-session")
                        return object : ExecutionSession {
                            override val capabilities = ExecutionCapabilities()
                            override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { submitted = input; return ExecutionAcceptance() }
                            override suspend fun cancel() {}
                            override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                        }
                    }
                }
                val coordinator = ExecutionCoordinator(registry, factory, backgroundScope, log, recovery)
                val admitted = coordinator.send(SendParams(agent, null, "hello", submissionId = "admission"))
                runCurrent()
                assertEquals("admission", submitted!!.submissionId)
                assertEquals(admitted.runId, submitted!!.runId)
                val store = requireNotNull(receiving.store)
                val before = log.entries(agent, admitted.sessionId)
                val draft = listOf(SessionEntry.AssistantMessage("partial", "answer"))
                val cursor = RemoteCursor(SessionId("source-session"), position = 12, initialized = true,
                    submissions = if (streaming) mapOf("admission" to RemoteSubmission(admitted.runId, RemoteReceipt("remote", false))) else emptyMap(),
                    runs = if (streaming) mapOf("remote" to RemoteRun(live = LiveState(executionPhase = ExecutionPhase.Running, entries = draft))) else emptyMap())
                val entries = if (streaming) emptyList() else listOf(SessionEntry.AssistantMessage("answer", "answer"),
                    SessionEntry.RunEnded(admitted.runId.value, RunEndOutcome.Completed, nativeRef = "source-session"))
                val commits = listOf(RemoteCommit(admitted.runId, entries))
                fail = true
                assertFailsWith<IllegalStateException> { store.commitRemote(commits, cursor) }
                assertEquals(before, log.entries(agent, admitted.sessionId))
                assertEquals(before.size, database.sessions.range(admitted.sessionId).next)
                assertNull(store.remoteCursor())
                assertNull(durable.load().single().remoteCursor)
                assertTrue(durable.load().single().draft.isEmpty())
                fail = false
                store.commitRemote(commits, cursor)
                assertEquals(cursor, store.remoteCursor())
                assertEquals(cursor, RoomExecutionRecoveryStore(database).load().single().remoteCursor)
                assertEquals(before.size + entries.size, database.sessions.range(admitted.sessionId).next)
                if (streaming) {
                    assertEquals(draft, durable.load().single().draft)
                    coordinator.closeExecution(admitted.sessionId); runCurrent()
                    val restarted = ExecutionCoordinator(registry, null, backgroundScope, log, recovery)
                    repeat(2) { restarted.recover() }
                    val saved = log.entries(agent, admitted.sessionId)
                    assertEquals(draft, saved.filterIsInstance<SessionEntry.Notice>().single { it.code == "execution_interrupted" }.draft)
                    assertEquals(1, saved.filterIsInstance<SessionEntry.RunEnded>().size)
                    assertTrue(saved.none { it is SessionEntry.AssistantMessage })
                    assertTrue(durable.load().single().draft.isEmpty())
                    return@with
                }
                receiving.boundSink().publish(AgentEvent.RunFinished(admitted.runId))
                receiving.boundSink().publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
                runCurrent()
                coordinator.join(admitted.sessionId)
                assertEquals(1, log.entries(agent, admitted.sessionId).filterIsInstance<SessionEntry.RunEnded>().size)
                assertEquals(cursor, durable.load().single().remoteCursor)
            } finally { database.close() }
        }
    }
}
