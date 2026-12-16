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
    test("mapped commits and cursor roll back together and survive reloading together") {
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
                val cursor = RemoteCursor(SessionId("source-session"), position = 12, initialized = true)
                val entries = listOf(SessionEntry.AssistantMessage("answer", "answer"),
                    SessionEntry.RunEnded(admitted.runId.value, RunEndOutcome.Completed, nativeRef = "source-session"))
                val commits = listOf(RemoteCommit(admitted.runId, entries))
                fail = true
                assertFailsWith<IllegalStateException> { store.commitRemote(commits, cursor) }
                assertEquals(before, log.entries(agent, admitted.sessionId))
                assertEquals(before.size, database.sessions.range(admitted.sessionId).next)
                assertNull(store.remoteCursor())
                assertNull(durable.load().single().remoteCursor)
                fail = false
                store.commitRemote(commits, cursor)
                assertEquals(cursor, store.remoteCursor())
                assertEquals(cursor, RoomExecutionRecoveryStore(database).load().single().remoteCursor)
                assertEquals(before.size + entries.size, database.sessions.range(admitted.sessionId).next)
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
