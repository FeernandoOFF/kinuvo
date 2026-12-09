package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.Notification
import kinuvo.protocol.approval.*
import kinuvo.protocol.push.PushKind
import kinuvo.protocol.routine.*
import kinuvo.protocol.service.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.test.advanceUntilIdle
import kotlin.test.*

private class PushNotificationsTestFixture {
    val fixture = RuntimeFixture()
    val pushed = mutableListOf<Notification>()
    var devices = 1
    var failures = emptyList<String>()
    inner class PushFixture : DevicePush  {
        override suspend fun send(notification: Notification) = Pushed(devices, failures).also { pushed += notification }
        override fun close() {}
    }
    val push = PushFixture()
}

val PushNotificationsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { PushNotificationsTestFixture() } asContextForEach {
        test("action kinds match the event", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val notifications = Notifications(fixture.runtime(), this, routineOf = { null }, devices = push)
                    val agent = fixture.agent.id
                    val session = SessionId("s1")
                    notifications.on(agent, session, AgentEvent.InteractionRequested(PendingInteraction.Approval(InteractionId("approval"), ToolCallId("tool"), "shell", "{}")))
                    notifications.on(agent, session, AgentEvent.RunFinished(RunId("run")))
                    notifications.on(agent, session, AgentEvent.InteractionRequested(PendingInteraction.Questions(InteractionId("q"), ToolCallId("f"), "Question", emptyList())))
                    advanceUntilIdle()
                    assertEquals(listOf(PushKind.Approval, PushKind.Reply, PushKind.Other), pushed.map { it.kind })
                    assertEquals(InteractionId("approval"), pushed.first().approvalId)
                    val routine = RoutineRef("routine", "Morning")
                    notifications.routineRan(RoutineRan(agent, routine, RunStatus.Ok, session, summary = "Done"))
                    notifications.routineRan(RoutineRan(agent, routine, RunStatus.Ok, null, summary = "Done"))
                    notifications.routineRan(RoutineRan(agent, routine, RunStatus.Error, session, error = "Failed"))
                    advanceUntilIdle()
                    assertEquals(listOf(PushKind.Reply, PushKind.Other, PushKind.Reply), pushed.takeLast(3).map { it.kind })
                }
            }
        }

        test("pushes only while turned on", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val notifications = Notifications(fixture.runtime(), this, routineOf = { null }, devices = push)
                    notifications.on(fixture.agent.id, SessionId("s1"), AgentEvent.InteractionRequested(PendingInteraction.Questions(InteractionId("q1"), ToolCallId("f1"), "Which flight?", emptyList())))
                    advanceUntilIdle()
                    assertEquals(listOf("Which flight?"), pushed.map { it.body })
                    fixture.push = false
                    notifications.on(fixture.agent.id, SessionId("s1"), AgentEvent.InteractionRequested(PendingInteraction.Questions(InteractionId("q2"), ToolCallId("f2"), "Which seat?", emptyList())))
                    advanceUntilIdle()
                    assertEquals(1, pushed.size)
                }
            }
        }

        test("test notifications reach pushed devices", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val notifications = Notifications(fixture.runtime(), this, routineOf = { null }, devices = push)
                    assertEquals(ServiceTestResult("Pushed to 1 Device"), notifications.test(TestServiceParams(ServiceKind.Notifications, input = "ping")))
                    assertEquals("ping", pushed.single().body)
                    devices = 0
                    assertEquals("No paired Device receives pushes yet", notifications.test(TestServiceParams(ServiceKind.Notifications)).error)
                    assertEquals("Pick a provider first", notifications.test(TestServiceParams(ServiceKind.Notifications, ServiceSettings(push = false))).error)
                    failures = listOf("https://push.example: HTTP 530")
                    assertEquals("Couldn't push to https://push.example: HTTP 530", notifications.test(TestServiceParams(ServiceKind.Notifications)).error)
                    devices = 1
                    assertEquals("Pushed to 1 Device. Couldn't push to https://push.example: HTTP 530", notifications.test(TestServiceParams(ServiceKind.Notifications)).error)
                    fixture.providerTest = ServiceTestResult("Sent")
                    val withNtfy = TestServiceParams(ServiceKind.Notifications, ServiceSettings("ntfy"))
                    assertEquals("Sent, and pushed to 1 Device. Couldn't push to https://push.example: HTTP 530", notifications.test(withNtfy).error)
                    fixture.providerTest = ServiceTestResult(error = "ntfy: HTTP 500")
                    assertEquals("ntfy: HTTP 500. Pushed to 1 Device. Couldn't push to https://push.example: HTTP 530", notifications.test(withNtfy).error)
                    failures = emptyList()
                    assertEquals("ntfy: HTTP 500. Pushed to 1 Device", notifications.test(withNtfy).error)
                    fixture.providerTest = ServiceTestResult("Sent")
                    assertEquals(ServiceTestResult("Sent, and pushed to 1 Device"), notifications.test(withNtfy))
                    assertEquals(8, pushed.size)
                }
            }
        }
    }
}
