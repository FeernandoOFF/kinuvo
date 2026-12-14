package kinuvo.ui.e2e

import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.ServerPlugin
import kinuvo.testing.server.FakeTool
import kinuvo.testing.server.FakeTools
import kinuvo.protocol.Api
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.Risk
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals

private class ToolFlowTestFixture {
    val tools: List<ServerPlugin> = listOf(FakeTools(
        FakeTool("read_file") { args ->
            when (val path = args.getValue("path").jsonPrimitive.content) {
                "notes.txt" -> "Fixture file contents"
                else -> error("Fixture permission denied for $path")
            }
        },
        FakeTool("shell", Risk.Medium, reason = "Runs a test command") { "test" },
        FakeTool("long_task") { awaitCancellation() },
    ))
}

val ToolFlowTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ToolFlowTestFixture() } asContextForEach {
        test("stopping a running tool ends its card") {
            with(it) {
                appTest("tool-stopped", tools, script = {
                    on("Hello from Maestro") { toolCall("read_file", """{"path":"notes.txt"}"""); reply("File read completed") }
                    on("Wait please") { toolCall("long_task"); reply("unreachable") }
                }) {
                    sendFirstMessage()
                    await("File read completed")
                    tap("Message")
                    type("Wait please")
                    tap("Send")
                    await("Running")
                    tap("Stop")
                    gone("Running")
                    screenshot("tool-stopped")
                    requests(ChatOperations.Stop, 1)
                }
            }
        }

        test("tool success shows its result") {
            with(it) {
                appTest("tool-success", tools, script = {
                    on("Hello from Maestro") { toolCall("read_file", """{"path":"notes.txt"}"""); reply("File read completed") }
                }) {
                    sendFirstMessage()
                    await("File read completed")
                    scrollTo("read_file")
                    tap("read_file")
                    await("Fixture file contents")
                    screenshot("tool-result")
                    requests(ChatOperations.Send, 1)
                    requestsPerStream(SessionOperations.Subscribe)
                }
            }
        }

        test("tool error shows the failure") {
            with(it) {
                appTest("tool-error", tools, script = {
                    on("Hello from Maestro") { toolCall("read_file", """{"path":"locked.txt"}"""); reply("Could not read the file") }
                }) {
                    sendFirstMessage()
                    await("Could not read the file")
                    scrollTo("read_file")
                    tap("read_file")
                    await(".*Fixture permission denied for locked.txt.*")
                    screenshot("tool-error")
                    requestsPerStream(SessionOperations.Subscribe)
                }
            }
        }

        test("approval allows once") {
            with(it) {
                appTest("approval", tools, script = {
                    on("Hello from Maestro") { toolCall("shell", """{"command":"echo test"}"""); reply("Approved action completed") }
                }) {
                    sendFirstMessage()
                    scrollTo("Allow shell\\?")
                    await("Runs a test command")
                    screenshot("approval")
                    tap("Allow once")
                    await("Approved action completed")
                    gone("Allow once")
                    screenshot("approved")
                    requests(ChatOperations.Send, 1)
                    requests(SessionOperations.Respond, 1)
                    assertEquals(ApprovalDecision.AllowOnce, (server.spy.params(SessionOperations.Respond).single().answer as InteractionAnswer.Approval).decision)
                }
            }
        }

        test("approval deny sends the note") {
            with(it) {
                appTest("approval-deny", tools, script = {
                    on("Hello from Maestro") { toolCall("shell", """{"command":"echo test"}"""); reply("Action was denied") }
                }) {
                    sendFirstMessage()
                    scrollTo("Allow shell\\?")
                    tap("Add note")
                    tap("What to do instead")
                    type("Do not run this command")
                    screenshot("deny-note")
                    tap("Deny")
                    await("Action was denied")
                    gone("Allow once")
                    screenshot("denied")
                    requestsPerStream(DeviceOperations.Tools)
                    requests(SessionOperations.Create, 1)
                    requests(ChatOperations.Send, 1)
                    requestsPerStream(SessionOperations.Subscribe)
                    requests(SessionOperations.Respond, 1)
                    assertEquals(ApprovalDecision.Deny("Do not run this command"), (server.spy.params(SessionOperations.Respond).single().answer as InteractionAnswer.Approval).decision)
                }
            }
        }
    }
}
