package kinuvo.plugins.ntfy

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.plugin.PluginHttpRequest
import kinuvo.protocol.plugin.PluginHttpResponse
import kinuvo.protocol.session.SessionId
import kinuvo.server.plugin.Notification
import kinuvo.server.plugin.format2.*
import kotlin.test.*

private class NtfyTestFixture {
    val plugin = NtfyPlugin()
    val requests = mutableListOf<PluginHttpRequest>()
    var status = 200
    val secrets = mutableMapOf("topic" to "kinuvo-x7")
    val call = Call { message ->
        when (val payload = message.payload) {
            is HttpCall -> { requests += payload.request; message.result(HttpResult(PluginHttpResponse(status, emptyMap(), "{}"))) }
            is SecretCall -> message.result(SecretValue(secrets[payload.name]))
            else -> message.failure(Refused(message.target))
        }
    }

    suspend fun send(notification: Notification): Envelope =
        plugin.handle(Envelope(1, Envelope.Kind.Call, Envelope.service("ntfy"), Notify(notification)), call)
}

val NtfyTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { NtfyTestFixture() } asContextForEach {
        test("publishes to the topic", testConfig = TestConfig.testScope(true)) {
            with(it) {
                assertEquals(Envelope.Kind.Result, send(Notification("Kai needs an Approval", "shell: rm -rf build", AgentId("kai"), SessionId("20261005-1200-ab12"), urgent = true)).kind)
                val request = requests.last()
                assertEquals("url" to null, request.network to request.headers["Authorization"])
                assertEquals("""{"topic":"kinuvo-x7","title":"Kai needs an Approval","message":"shell: rm -rf build","priority":4,""" +
                    """"click":"kinuvo://chat/kai/20261005-1200-ab12","actions":[{"action":"view","label":"Open in Kinuvo","url":"kinuvo://chat/kai/20261005-1200-ab12"}]}""", request.body)

                secrets["token"] = "tk_1"
                send(Notification("Kai replied", ""))
                assertEquals("Bearer tk_1", requests.last().headers["Authorization"])
                assertContains(requests.last().body!!, """"message":"Kai replied","priority":3""")
            }
        }

        test("reports failures", testConfig = TestConfig.testScope(true)) {
            with(it) {
                status = 403
                val answer = send(Notification("t", "b"))
                assertEquals(Envelope.Kind.Failure, answer.kind)
                assertEquals("ntfy failed (HTTP 403): {}", (answer.payload as Failure).message)
                assertEquals(Envelope.Kind.Failure, plugin.handle(Envelope(2, Envelope.Kind.Call, Envelope.service("ntfy"), Search("x", 1, false)), call).kind)
            }
        }
    }
}
