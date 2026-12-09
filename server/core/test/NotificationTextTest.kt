package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.session.ToolCallId
import kotlin.test.assertEquals

private class NotificationTextTestFixture {
    fun approval(tool: String, args: String, plugin: String = "kinuvo.mcp", reason: String? = null) =
        PendingInteraction.Approval(InteractionId("a1"), ToolCallId("c1"), tool, args, reason = reason, identity = ToolIdentity(PluginInstanceId(plugin), tool))
}

val NotificationTextTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { NotificationTextTestFixture() } asContextForEach {
        test("shell approvals show the command") {
            with(it) {
                val event = approval("shell", """{"command":"git push origin main\necho done","timeout":30}""", "kinuvo.exec", "Pushes to a remote")
                assertEquals("Kai wants to run a command" to "git push origin main\nPushes to a remote", approvalText("Kai", event))
            }
        }

        test("other approvals show the tool and its main argument") {
            with(it) {
                assertEquals("Kai needs an Approval" to "Allow write file: notes/todo.md", approvalText("Kai", approval("write_file", """{"path":"notes/todo.md","content":"x"}""")))
                assertEquals("Kai needs an Approval" to "Allow delete?", approvalText("Kai", approval("delete", """{"id":4}""")))
                assertEquals("Kai needs an Approval" to "Allow send: Sends email", approvalText("Kai", approval("send", "not json", reason = "Sends email")))
            }
        }

        test("markdown becomes plain text") {
            with(it) {
                assertEquals("Done\nSee the docs for why.\nrun_code and snake_case stay",
                    plainText("## Done\n\nSee [the docs](https://x.dev) for **why**.\n\n- `run_code` and snake_case stay"))
                assertEquals("val x = 1", plainText("```kotlin\nval x = 1\n```"))
            }
        }
    }
}
