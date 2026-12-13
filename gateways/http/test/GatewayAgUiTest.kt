// Real loopback sockets: a stock AG-UI client reads the run's SSE response as it streams.
@file:RealTime

package kinuvo.gateways.http

import com.networknt.schema.InputFormat
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.readUTF8Line
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.StopParams
import kinuvo.testing.RealTime
import kinuvo.testing.server.FakeTool
import kinuvo.testing.server.FakeTools
import kinuvo.testing.server.TestServer
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

private val work = AgentId("work")
private val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    .getSchema(requireNotNull(object {}.javaClass.getResourceAsStream("/agui/schema.json")).readBytes().decodeToString())
private val inputSchema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    .getSchema(requireNotNull(object {}.javaClass.getResourceAsStream("/agui/schema.json")).readBytes().decodeToString().replace("\"\$ref\": \"#/\$defs/Event\"", "\"\$ref\": \"#/\$defs/RunAgentInput\""))

/** What a stock AG-UI client sends: a `RunAgentInput` with the conversation so far, the client's own tools and state. */
private fun input(session: SessionInfo, runId: String, text: String? = null, resume: JsonArray? = null): JsonObject = buildJsonObject {
    put("threadId", session.id.value)
    put("runId", runId)
    put("protocolVersion", "1.0")
    put("state", buildJsonObject {})
    putJsonArray("messages") {
        add(buildJsonObject { put("id", "m0"); put("role", "assistant"); put("content", "Earlier reply") })
        if (text != null) add(buildJsonObject { put("id", "m-$runId"); put("role", "user"); put("content", text) })
    }
    putJsonArray("tools") {}
    putJsonArray("context") {}
    resume?.let { put("resume", it) }
}.also { body ->
    val errors = inputSchema.validate(body.toString(), InputFormat.JSON)
    assertTrue(errors.isEmpty(), "the client's input conforms: $errors")
}

private class Response(val status: HttpStatusCode, val events: Channel<AgUiEvent>, val error: WireError?)

/** Posts [body] the way an AG-UI `HttpAgent` does and parses its `data:` lines, checking each event against the pinned schema. */
private suspend fun Gateway.run(token: String?, body: JsonObject, agent: AgentId = work, session: String = body["threadId"].toString().trim('"')): Response {
    val events = Channel<AgUiEvent>(Channel.UNLIMITED)
    val status = CompletableDeferred<Pair<HttpStatusCode, WireError?>>()
    scope.async {
        http.preparePost("$url/agui/agents/${agent.value}/sessions/$session") {
            token?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            accept(ContentType.Text.EventStream)
            setBody(body.toString())
        }.execute { response ->
            if (response.status != HttpStatusCode.OK) return@execute status.complete(response.status to ProtocolJson.decodeFromString(WireError.serializer(), response.bodyAsText()))
            assertEquals(ContentType.Text.EventStream, response.headers["Content-Type"]?.let(ContentType::parse)?.withoutParameters())
            status.complete(response.status to null)
            val channel = response.bodyAsChannel()
            while (true) {
                val line = channel.readUTF8Line() ?: break
                if (!line.startsWith("data: ")) continue
                val json = line.removePrefix("data: ")
                val errors = schema.validate(json, InputFormat.JSON)
                assertTrue(errors.isEmpty(), "$json\n$errors")
                events.send(ProtocolJson.decodeFromString(AgUiEvent.serializer(), json))
            }
            events.close()
        }
    }.invokeOnCompletion { events.close(it) }
    val (code, error) = within { status.await() }
    return Response(code, events, error)
}

/** Every event until the response ends, which a conforming stream does right after its terminal event. */
private suspend fun Response.all(): List<AgUiEvent> = within { buildList { for (event in events) add(event) } }.also { events ->
    assertIs<AgUiEvent.RunStarted>(events.first())
    assertTrue(events.last() is AgUiEvent.RunFinished || events.last() is AgUiEvent.RunError, "${events.last()}")
    assertEquals(1, events.count { it is AgUiEvent.RunStarted || it is AgUiEvent.RunFinished || it is AgUiEvent.RunError } - 1, "one run: $events")
}

private fun resume(id: String, payload: JsonElement?, status: String = "resolved") = buildJsonArray {
    add(buildJsonObject { put("interruptId", id); put("status", status); payload?.let { put("payload", it) } })
}

private val lookup = FakeTool("lookup") { "found it" }
private val deploy = FakeTool("deploy", Risk.High, reason = "Pushes to production") { "deployed" }

private fun server(hold: CompletableDeferred<Unit>? = null, sessions: MutableList<SessionInfo>): suspend () -> TestServer = {
    TestServer.start(
        plugins = listOf(FakeTools(lookup, deploy)),
        script = {
            on("please look") { toolCall("lookup"); reply("Done looking") }
            on("please deploy") { toolCall("deploy"); reply("Done deploying") }
            on("please wait") { reply("Waited", after = hold) }
            on("please fail") { fail("The model broke") }
        },
        scenario = { sessions += session(agent("work")) },
    )
}

val GatewayAgUiTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a stock client's run streams its text and tool calls and finishes") {
        val sessions = mutableListOf<SessionInfo>()
        gateway(start = server(sessions = sessions)) {
            val token = server.pairDevice("client")
            val events = run(token, input(sessions.single(), "client-run-1", "please look")).all()
            val started = assertIs<AgUiEvent.RunStarted>(events.first())
            assertEquals(sessions.single().id.value, started.threadId)
            val call = events.filterIsInstance<AgUiEvent.ToolCallStart>().single()
            assertEquals("lookup", call.toolCallName)
            assertTrue(events.any { it is AgUiEvent.ToolCallEnd && it.toolCallId == call.toolCallId })
            assertEquals("found it", events.filterIsInstance<AgUiEvent.ToolCallResult>().single().content)
            assertTrue(events.filterIsInstance<AgUiEvent.TextMessageContent>().joinToString("") { it.delta }.contains("Done looking"))
            assertEquals(RunOutcome.Success(), assertIs<AgUiEvent.RunFinished>(events.last()).outcome)
            assertEquals(started.runId, (events.last() as AgUiEvent.RunFinished).runId)
        }
    }

    test("an approval interrupts the run, and a resume run answers it and continues") {
        val sessions = mutableListOf<SessionInfo>()
        gateway(start = server(sessions = sessions)) {
            val token = server.pairDevice("client")
            val session = sessions.single()
            val first = run(token, input(session, "run-1", "please deploy")).all()
            val interrupt = assertIs<RunOutcome.Interrupted>(assertIs<AgUiEvent.RunFinished>(first.last()).outcome).interrupts.single()
            assertEquals("tool_call", interrupt.reason)
            assertEquals(first.filterIsInstance<AgUiEvent.ToolCallStart>().single().toolCallId, interrupt.toolCallId)

            val unknown = run(token, input(session, "run-2", resume = resume("not-open", buildJsonObject { put("decision", "allow_once") })))
            assertEquals(WireErrorCode.InvalidParams, unknown.error?.code, "every open interrupt, and only those, is answered")
            val malformed = run(token, input(session, "run-2", resume = resume(interrupt.id, buildJsonObject { put("decision", "maybe") })))
            assertEquals(WireErrorCode.InvalidParams, malformed.error?.code)

            val second = run(token, input(session, "run-2", resume = resume(interrupt.id, buildJsonObject { put("decision", "allow_once") }))).all()
            assertEquals("${(first.first() as AgUiEvent.RunStarted).runId}~1", (second.first() as AgUiEvent.RunStarted).runId)
            assertEquals("deployed", second.filterIsInstance<AgUiEvent.ToolCallResult>().single().content)
            assertEquals(RunOutcome.Success(), assertIs<AgUiEvent.RunFinished>(second.last()).outcome)

            val stale = run(token, input(session, "run-3", resume = resume(interrupt.id, null, status = "cancelled")))
            assertEquals(WireErrorCode.Conflict, stale.error?.code, "an interrupt answered already is no longer open")
        }
    }

    test("a denied interrupt continues the run without the tool") {
        val sessions = mutableListOf<SessionInfo>()
        gateway(start = server(sessions = sessions)) {
            val token = server.pairDevice("client")
            val session = sessions.single()
            val first = run(token, input(session, "run-1", "please deploy")).all()
            val interrupt = assertIs<RunOutcome.Interrupted>((first.last() as AgUiEvent.RunFinished).outcome).interrupts.single()
            val second = run(token, input(session, "run-2", resume = resume(interrupt.id, null, status = "cancelled"))).all()
            assertTrue(second.filterIsInstance<AgUiEvent.ToolCallResult>().none { it.content == "deployed" })
            assertIs<AgUiEvent.RunFinished>(second.last())
        }
    }

    test("a message sent while a run is going is queued with a contentless run, and stop cancels the running one") {
        val sessions = mutableListOf<SessionInfo>()
        val hold = CompletableDeferred<Unit>()
        gateway(start = server(hold, sessions)) {
            val token = server.pairDevice("client")
            val session = sessions.single()
            val running = run(token, input(session, "run-1", "please wait"))
            val started = within { running.events.receive() }
            assertIs<AgUiEvent.RunStarted>(started)

            val queued = run(token, input(session, "run-2", "please look")).all()
            assertEquals(listOf("run-2", "run-2"), queued.map { (it as? AgUiEvent.RunStarted)?.runId ?: (it as AgUiEvent.RunFinished).runId })
            assertEquals(RunOutcome.Success(), (queued.last() as AgUiEvent.RunFinished).outcome)

            assertNull(post(ChatOperations.Stop, StopParams(session.id), token, null))
            val rest = within { buildList { for (event in running.events) add(event) } }
            assertEquals(RunOutcome.Cancelled, assertIs<AgUiEvent.RunFinished>(rest.last()).outcome)
            hold.complete(Unit)
        }
    }

    test("a model failure ends the run with RUN_ERROR, and refused requests answer with an HTTP error") {
        val sessions = mutableListOf<SessionInfo>()
        gateway(start = server(sessions = sessions)) {
            val token = server.pairDevice("client")
            val session = sessions.single()
            val failed = run(token, input(session, "run-1", "please fail")).all()
            assertIs<AgUiEvent.RunError>(failed.last())

            assertEquals(HttpStatusCode.Unauthorized, run(null, input(session, "run-2", "hello")).status)
            assertEquals(HttpStatusCode.Unauthorized, run("not-a-token", input(session, "run-2", "hello")).status)
            assertEquals(WireErrorCode.InvalidParams, run(token, input(session, "run-2", "hello"), session = "another-session").error?.code, "the thread is the route's Session")
            assertEquals(WireErrorCode.InvalidParams, run(token, input(session, "run-2")).error?.code, "the last message is the new user message")
            assertTrue(run(token, input(session, "run-2", "hello"), agent = AgentId("missing")).status != HttpStatusCode.OK)
            assertEquals(WireErrorCode.Conflict, run(token, input(session, "run-2", resume = resume("i1", JsonPrimitive(true)))).error?.code, "nothing is waiting")
        }
    }
}
