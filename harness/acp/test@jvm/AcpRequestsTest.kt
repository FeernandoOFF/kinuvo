package kinuvo.harness.acp

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.SessionId
import kinuvo.harness.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import kotlin.test.*

private class AcpRequestsTestFixture {
    fun decode(json: String) = decodePrompt("source", AcpRequestKind.Question, ProtocolJson.parseToJsonElement(json))
}

val AcpRequestsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AcpRequestsTestFixture() } asContextForEach {
        test("forms preserve typed choices defaults and validate before encoding") {
            with(it) {
                val prompt = decode("""{"message":"Visit https://example.com/private?token=secret","requestedSchema":{"type":"object","required":["n"],"properties":{"n":{"type":"integer","default":2},"ok":{"type":"boolean"},"items":{"type":"array","items":{"oneOf":[{"const":"a","title":"Alpha"}]}}}}}""")
                val asked = prompt.interaction as PendingInteraction.Questions
                assertEquals("Visit example.com", asked.title)
                assertEquals(listOf("2"), asked.questions[0].default)
                val result = prompt.encodeAnswer(ProtocolJson.parseToJsonElement("""{"answers":{"n":["3"],"ok":["Yes"],"items":["Alpha"]}}"""))
                assertEquals(ProtocolJson.parseToJsonElement("""{"action":"accept","content":{"n":3,"ok":true,"items":["a"]}}"""), result)
                assertFailsWith<IllegalArgumentException> { prompt.encodeAnswer(ProtocolJson.parseToJsonElement("""{"answers":{"n":["oops"]}}""")) }
                assertEquals("decline", prompt.encodeAnswer(JsonNull).jsonObject["action"]!!.jsonPrimitive.content)
            }
        }

        test("links are validated and redacted") {
            with(it) {
                assertIs<PendingInteraction.Unsupported>(decode("""{"mode":"url","url":"file:///private","message":"Sign in"}""").interaction)
                val prompt = decode("""{"mode":"url","url":"https://example.com/path?token=secret","message":"Open https://example.com/path?token=secret"}""")
                val link = prompt.interaction as PendingInteraction.OpenLink
                assertEquals("example.com", link.site)
                assertEquals("Open example.com", link.message)
                assertEquals("accept", prompt.encodeAnswer(ProtocolJson.parseToJsonElement("""{"opened":true}""")).jsonObject["action"]!!.jsonPrimitive.content)
            }
        }

        test("cancellation releases waiters and keeps next turn usable") {
            with(it) {
                val snapshots = MutableStateFlow<ExecutionSnapshot?>(null)
                val state = ExecutionState(SessionId("s"), changed = { snapshots.value = it })
                val broker = ExecutionBroker(state)
                val owner = AcpRequests(broker)
                val prompt = AcpPrompt(PendingInteraction.HarnessApproval(InteractionId("source"), "Run?", null, listOf(ExternalApprovalOption("yes", "Allow", "allow_once"))))
                suspend fun asked() = snapshots.filterNotNull().first { it.pending.isNotEmpty() }.pending.single().id
                val first = async { owner.ask(prompt) }
                val old = asked()
                owner.cancel()
                // cancel() ends the waiting ask; its caller completes once it resumes.
                first.join()
                assertTrue(first.isCancelled)
                assertTrue(state.snapshot().pending.isEmpty())
                assertFalse(broker.answer(old, JsonNull))
                val second = async { owner.ask(prompt) }
                assertTrue(broker.answer(asked(), JsonNull))
                assertEquals(JsonNull, second.await())
            }
        }
    }
}
