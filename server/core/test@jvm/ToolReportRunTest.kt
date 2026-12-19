package kinuvo.server

import kinuvo.testing.fixedSources
import kinuvo.testing.testClock

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.harness.builtin.NativeExecutionFactory
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ModelProfile
import kinuvo.harness.ModelSelection
import kinuvo.harness.NativeHarnessHost
import kinuvo.harness.NativeReflection
import kinuvo.harness.NativeRun
import kinuvo.harness.RunKind
import kinuvo.protocol.model.ModelTier
import kinuvo.server.tools.ToolService
import kinuvo.server.execution.Admission
import kinuvo.testing.harness.scriptedModel
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.ToolCallId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlin.test.*

val ToolReportRunTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("report queues behind the active run", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.transcripts.createSession(fixture.agent.id, "")
            val release = CompletableDeferred<Unit>()
            var calls = 0
            val model = scriptedModel { _, _ -> flow {
                calls++
                if (calls == 1) release.await()
                emit(StreamFrame.End())
            } }
            val service = ToolService(emptyList())
            val host = object : NativeHarnessHost {
                override val sources = fixedSources()
                override suspend fun run(agentId: AgentId, sessionId: SessionId, input: ExecutionInput) =
                    NativeRun(fixture.agent, fixture.store, ModelSelection(fixture.agent.config, null), service, service, profile = ModelProfile.of(ModelTier.Frontier))
                override suspend fun reflection(agentId: AgentId, sessionId: SessionId): NativeReflection = error("No Reflection")
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, NativeExecutionFactory(host, modelFactory = { model }), fixture.sources.ids)
            val first = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("start")))
            runCurrent()
            val report = SessionEntry.ToolReport("shell", ToolCallId("call"), "exit 0: done")
            val second = async { runs.admit(session.id, Admission(fixture.agent, ExecutionInput("", kind = RunKind.Chat(report = report)), busy = Runs.WhenBusy.WaitThenStart)) }
            runCurrent()
            assertFalse(second.isCompleted)
            assertEquals(1, calls)
            release.complete(Unit)
            first.job.join()
            second.await().job.join()
            val entries = fixture.store.entries(fixture.agent.id, session.id)
            assertEquals(report.content, entries.filterIsInstance<SessionEntry.ToolReport>().single().content)
            assertEquals(1, entries.filterIsInstance<SessionEntry.UserMessage>().size)
            assertEquals(2, calls)
        }
    }
}
