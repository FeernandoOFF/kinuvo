package kinuvo.testing.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.RunKind
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.routine.RunStatus
import kinuvo.protocol.routine.Trigger
import kinuvo.testing.testSources
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
val ScheduledRoutineTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a one-off routine fires once its time is reached on virtual time", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val sources = testSources(epoch = Instant.fromEpochMilliseconds(1_790_000_000_000L))
            val due = sources.clock.now().toEpochMilliseconds() + 2.hours.inWholeMilliseconds
            val server = TestServer.start(
                script = { on("Check the build") { reply("Build is green") } },
                schedule = true,
                sources = sources,
                scenario = { routine(agent("work"), "Build check", "Check the build", Trigger.Once(due)) },
            )
            try {
                runCurrent()
                assertTrue(server.prompts.inputs.isEmpty(), "must not fire before it is due")
                advanceTimeBy(1.hours + 59.minutes)
                runCurrent()
                assertTrue(server.prompts.inputs.isEmpty(), "must not fire a minute early")
                advanceTimeBy(2.minutes)
                runCurrent()
                settleUntil({ runCurrent() }) { server.prompts.inputs.isNotEmpty() }
                val sent = server.prompts.inputs.single()
                assertIs<RunKind.Routine>(sent.kind)
                val agent = server.harness.store.agents().single { it.id == AgentId("work") }
                suspend fun routine() = server.harness.routines.list(agent).single { it.name == "Build check" }
                settleUntil({ runCurrent() }) { routine().lastStatus == RunStatus.Ok }
                val routine = routine()
                assertEquals(RunStatus.Ok, routine.lastStatus)
                assertEquals(false, routine.enabled)
            } finally { server.stop() }
        }
    }
}
