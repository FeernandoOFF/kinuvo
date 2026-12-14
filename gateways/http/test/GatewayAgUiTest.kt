// Real loopback sockets: a stock AG-UI client reads the run's SSE response as it streams.
@file:RealTime

package kinuvo.gateways.http

import com.networknt.schema.InputFormat
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.post
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kinuvo.protocol.runtime.BrowserAuth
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
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.Question
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.StopParams
import kinuvo.testing.RealTime
import kinuvo.testing.server.FakeHarness
import kinuvo.testing.server.FakeTool
import kinuvo.testing.server.FakeTools
import kinuvo.testing.server.TestServer
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
private suspend fun Response.all(): List<AgUiEvent> = within {
    assertEquals(HttpStatusCode.OK, status, error.toString())
    buildList { for (event in events) add(event) }
}.also { events ->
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
    test("AG-UI and native bootstrap refuse cookies even with a valid bearer") {
        gateway {
            val token = server.pairDevice()
            for (path in listOf("agui/agents/default/sessions/missing", "auth/device")) {
                for (bearer in listOf(false, true)) {
                    val response = http.post("$url/$path") {
                        header(HttpHeaders.Cookie, "${BrowserAuth.Cookie}=$token")
                        header(BrowserAuth.ClientHeader, BrowserAuth.ClientVersion)
                        if (bearer) bearerAuth(token)
                        setBody("{}")
                    }
                    assertEquals(HttpStatusCode.Unauthorized, response.status)
                }
            }
        }
    }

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

            val retry = run(token, input(session, "run-1", "please deploy")).all()
            assertEquals("run-1", (retry.first() as AgUiEvent.RunStarted).runId)
            assertEquals(interrupt.id, assertIs<RunOutcome.Interrupted>((retry.last() as AgUiEvent.RunFinished).outcome).interrupts.single().id)
            assertEquals(WireErrorCode.Conflict, run(token, input(session, "run-1", "different")).error?.code)
            assertEquals(WireErrorCode.Conflict, run(token, input(session, "new", "please look")).error?.code)
            assertEquals(1, server.harness.store.entries(work, session.id).filterIsInstance<SessionEntry.UserMessage>().size)

            val unknown = run(token, input(session, "run-2", resume = resume("not-open", buildJsonObject { put("decision", "allow_once") })))
            assertEquals(WireErrorCode.InvalidParams, unknown.error?.code, "every open interrupt, and only those, is answered")
            val malformed = run(token, input(session, "run-2", resume = resume(interrupt.id, buildJsonObject { put("decision", "maybe") })))
            assertEquals(WireErrorCode.InvalidParams, malformed.error?.code)

            val objectDecision = run(token, input(session, "run-2", resume = resume(interrupt.id, buildJsonObject { put("decision", buildJsonObject {}) })))
            assertEquals(WireErrorCode.InvalidParams, objectDecision.error?.code)
            assertTrue(server.harness.approvals.waiting(InteractionId(interrupt.id)))
            val second = run(token, input(session, "run-2", resume = resume(interrupt.id, buildJsonObject { put("decision", "allow_once") }))).all()
            assertEquals("${(first.first() as AgUiEvent.RunStarted).runId}~1", (second.first() as AgUiEvent.RunStarted).runId)
            assertEquals("deployed", second.filterIsInstance<AgUiEvent.ToolCallResult>().single().content)
            assertEquals(RunOutcome.Success(), assertIs<AgUiEvent.RunFinished>(second.last()).outcome)
            assertTrue(server.harness.log.pending(session.id).isEmpty())

            val stale = run(token, input(session, "run-3", resume = resume(interrupt.id, null, status = "cancelled")))
            assertEquals(WireErrorCode.Conflict, stale.error?.code, "an interrupt answered already is no longer open")
        }
    }

    test("a matching external retry streams an open question and a new submission conflicts") {
        val fake = FakeHarness { askQuestions("Question", Question("q", "Continue?")); reply("done") }
        gateway(start = { TestServer.start(harnesses = listOf(fake), scenario = { externalAgent(fake, "work") }) }) {
            val token = server.pairDevice("client")
            val session = server.startSession(work)
            val body = input(session, "question-retry", "ask")
            val original = run(token, body).all()
            val interrupt = assertIs<RunOutcome.Interrupted>((original.last() as AgUiEvent.RunFinished).outcome).interrupts.single()
            val retry = run(token, body).all()
            assertEquals("question-retry", (retry.first() as AgUiEvent.RunStarted).runId)
            assertEquals(interrupt.id, assertIs<RunOutcome.Interrupted>((retry.last() as AgUiEvent.RunFinished).outcome).interrupts.single().id)
            assertEquals(WireErrorCode.Conflict, run(token, input(session, "new", "ask")).error?.code)
            assertEquals(WireErrorCode.Conflict, run(token, input(session, "question-retry", "different")).error?.code)
            assertEquals(1, server.harness.store.entries(work, session.id).filterIsInstance<SessionEntry.UserMessage>().size)
            run(token, input(session, "answer", resume = resume(interrupt.id, buildJsonObject { put("q", "yes") }))).all()
            assertEquals(2, run(token, body).all().size)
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

            val malformed = input(session, "bad-role", "hello").toMutableMap().also { body ->
                body["messages"] = buildJsonArray { add(buildJsonObject { put("role", buildJsonObject {}); put("content", "hello") }) }
            }
            assertEquals(WireErrorCode.InvalidParams, run(token, JsonObject(malformed)).error?.code)
            assertEquals(HttpStatusCode.Unauthorized, run(null, input(session, "run-2", "hello")).status)
            assertEquals(HttpStatusCode.Unauthorized, run("not-a-token", input(session, "run-2", "hello")).status)
            assertEquals(WireErrorCode.InvalidParams, run(token, input(session, "run-2", "hello"), session = "another-session").error?.code, "the thread is the route's Session")
            assertEquals(WireErrorCode.InvalidParams, run(token, input(session, "run-2")).error?.code, "the last message is the new user message")
            assertTrue(run(token, input(session, "run-2", "hello"), agent = AgentId("missing")).status != HttpStatusCode.OK)
            assertEquals(WireErrorCode.Conflict, run(token, input(session, "run-2", resume = resume("i1", JsonPrimitive(true)))).error?.code, "nothing is waiting")
        }
    }

    test("revoking a credential ends its run stream before later output") {
        val sessions = mutableListOf<SessionInfo>()
        val hold = CompletableDeferred<Unit>()
        gateway(start = server(hold, sessions)) {
            val token = server.pairDevice("client")
            val response = run(token, input(sessions.single(), "revoked", "please wait"))
            assertIs<AgUiEvent.RunStarted>(within { response.events.receive() })
            server.auth.revoke(server.auth.devices().single { it.name == "client" }.id)
            val rest = within { buildList { for (event in response.events) add(event) } }
            assertEquals(WireErrorCode.Unauthenticated, assertIs<AgUiEvent.RunError>(rest.single()).code)
            hold.complete(Unit)
            assertTrue(response.events.receiveCatching().isClosed)
        }
    }

    test("an external harness streams the admitted run through its terminal event") {
        val fake = FakeHarness { reply("External answer") }
        val sessions = mutableListOf<SessionInfo>()
        gateway(start = {
            TestServer.start(harnesses = listOf(fake), scenario = { externalAgent(fake, "work", "Work") }).also { sessions += it.startSession(work) }
        }) {
            val token = server.pairDevice("client")
            val events = run(token, input(sessions.single(), "external-run", "hello")).all()
            assertEquals("external-run", (events.first() as AgUiEvent.RunStarted).runId)
            assertEquals("external-run", (events.last() as AgUiEvent.RunFinished).runId)
            assertEquals("External answer", server.harness.store.entries(work, sessions.single().id).filterIsInstance<SessionEntry.AssistantMessage>().single().text)
            assertEquals(1, fake.sessions.single().prompts.size)
        }
    }

    test("concurrent retries admit one built in submission and return the original result") {
        val sessions = mutableListOf<SessionInfo>()
        val hold = CompletableDeferred<Unit>()
        gateway(start = server(hold, sessions)) {
            val token = server.pairDevice("client")
            val second = server.pairDevice("second")
            val params = SendParams(work, sessions.single().id, "please wait", submissionId = "retry")
            val results = coroutineScope {
                val a = async { transport(token).call(ChatOperations.Send, params) }
                val b = async { transport(second).call(ChatOperations.Send, params) }
                listOf(a.await(), b.await())
            }
            assertEquals(results.first(), results.last())
            val entries = server.harness.store.entries(work, sessions.single().id)
            assertEquals(1, entries.filterIsInstance<SessionEntry.UserMessage>().count { it.submissionId == "retry" })
            assertEquals(1, entries.filterIsInstance<SessionEntry.RunStarted>().size)
            assertCode(WireErrorCode.Conflict) { transport(token).call(ChatOperations.Send, params.copy(text = "different")) }
            hold.complete(Unit)
        }
    }

    test("HTTP retries follow an active run and finish completed and queued receipts without content") {
        val sessions = mutableListOf<SessionInfo>()
        val hold = CompletableDeferred<Unit>()
        gateway(start = server(hold, sessions)) {
            val token = server.pairDevice("client")
            val session = sessions.single()
            val body = input(session, "active-retry", "please wait")
            val first = run(token, body)
            assertIs<AgUiEvent.RunStarted>(within { first.events.receive() })
            val active = run(token, body)
            assertEquals("active-retry", assertIs<AgUiEvent.RunStarted>(within { active.events.receive() }).runId)
            val queuedBody = input(session, "queued-retry", "please look")
            val queued = run(token, queuedBody).all()
            assertEquals(queued, run(token, queuedBody).all())
            assertEquals(2, queued.size)
            hold.complete(Unit)
            val firstRest = within { buildList { for (event in first.events) add(event) } }
            val activeRest = within { buildList { for (event in active.events) add(event) } }
            assertEquals(firstRest, activeRest)
            assertEquals("Waited", activeRest.filterIsInstance<AgUiEvent.TextMessageContent>().joinToString("") { it.delta })
            assertIs<AgUiEvent.RunFinished>(activeRest.last())
            val completed = run(token, body).all()
            assertEquals(2, completed.size)
            assertEquals("active-retry", (completed.first() as AgUiEvent.RunStarted).runId)
            assertEquals(1, server.harness.store.entries(work, session.id).filterIsInstance<SessionEntry.UserMessage>().count { it.submissionId == "active-retry" })
        }
    }

    test("two idle snapshots racing admission start one run and queue the other") {
        val sessions = mutableListOf<SessionInfo>()
        val hold = CompletableDeferred<Unit>()
        val atSend = AtomicInteger()
        val both = CompletableDeferred<Unit>()
        gateway(runtime = { delegate -> object : OperationRuntime by delegate {
            override suspend fun invoke(operation: String, params: JsonElement, credential: Credential, stream: String?, request: String?): Outcome<JsonElement> {
                if (operation == ChatOperations.Send.name) {
                    if (atSend.incrementAndGet() == 2) both.complete(Unit)
                    both.await()
                }
                return delegate.invoke(operation, params, credential, stream, request)
            }
        } }, start = server(hold, sessions)) {
            val token = server.pairDevice("client")
            val (a, b) = coroutineScope {
                val a = async { run(token, input(sessions.single(), "race-a", "please wait")) }
                val b = async { run(token, input(sessions.single(), "race-b", "please wait")) }
                a.await() to b.await()
            }
            assertEquals(HttpStatusCode.OK, a.status)
            assertEquals(HttpStatusCode.OK, b.status)
            assertIs<AgUiEvent.RunStarted>(within { a.events.receive() })
            assertIs<AgUiEvent.RunStarted>(within { b.events.receive() })
            val queued = within { select { a.events.onReceive { it }; b.events.onReceive { it } } }
            assertIs<AgUiEvent.RunFinished>(queued)
            hold.complete(Unit)
            within { for (event in a.events) {}; for (event in b.events) {} }
        }
    }


    test("conflicting concurrent resumes claim one complete answer set") {
        val answers = CopyOnWriteArrayList<JsonElement>()
        val fake = FakeHarness {
            coroutineScope {
                launch { answers += askQuestions("A", Question("q", "A")) }
                launch { answers += askQuestions("B", Question("q", "B")) }
            }
            reply("Both answered")
        }
        val atResume = AtomicInteger()
        val both = CompletableDeferred<Unit>()
        gateway(runtime = { delegate -> object : OperationRuntime by delegate {
            override suspend fun invoke(operation: String, params: JsonElement, credential: Credential, stream: String?, request: String?): Outcome<JsonElement> {
                if (operation == SessionOperations.RespondBatch.name) {
                    if (atResume.incrementAndGet() == 2) both.complete(Unit)
                    both.await()
                }
                return delegate.invoke(operation, params, credential, stream, request)
            }
        } }, start = { TestServer.start(harnesses = listOf(fake), scenario = { externalAgent(fake, "work") }) }) {
            val token = server.pairDevice("client")
            val session = server.startSession(work)
            run(token, input(session, "questions", "ask")).all()
            within { while (server.harness.log.pending(session.id).size != 2) delay(10) }
            val ids = server.harness.log.pending(session.id).map { it.id.value }
            fun batch(value: String) = buildJsonArray {
                ids.forEach { id -> add(buildJsonObject {
                    put("interruptId", id); put("status", "resolved"); putJsonObject("payload") { put("q", value) }
                }) }
            }
            val responses = coroutineScope {
                val a = async { run(token, input(session, "resume-a", resume = batch("left"))) }
                val b = async { run(token, input(session, "resume-b", resume = batch("right"))) }
                listOf(a.await(), b.await())
            }
            assertEquals(1, responses.count { it.status == HttpStatusCode.OK })
            assertEquals(WireErrorCode.Conflict, responses.single { it.status != HttpStatusCode.OK }.error?.code)
            responses.single { it.status == HttpStatusCode.OK }.all()
            assertEquals(2, answers.size)
            assertEquals(1, answers.toSet().size, "both answers belong to the same resume")
        }
    }

    test("a forbidden approval in a resume leaves the authorized question unstaged") {
        val fake = FakeHarness {
            coroutineScope {
                launch { askQuestions("Question", Question("q", "Question")) }
                launch { askApproval("Approval") }
            }
            reply("Both answered")
        }
        gateway(start = { TestServer.start(harnesses = listOf(fake), scenario = { externalAgent(fake, "work") }) }) {
            val manager = server.pairDevice("manager")
            val device = server.pairDevice("device")
            val session = server.startSession(work)
            run(manager, input(session, "mixed", "ask")).all()
            within { while (server.harness.log.pending(session.id).size != 2) delay(10) }
            val pending = server.harness.log.pending(session.id).sortedBy { it !is PendingInteraction.Questions }
            val batch = buildJsonArray {
                pending.forEach { interaction -> add(buildJsonObject {
                    put("interruptId", interaction.id.value); put("status", "resolved")
                    putJsonObject("payload") { if (interaction is PendingInteraction.Questions) put("q", "yes") else put("optionId", "allow") }
                }) }
            }
            val refused = run(device, input(session, "forbidden", resume = batch))
            assertEquals(WireErrorCode.Forbidden, refused.error?.code)
            val snapshot = server.harness.log.capture(work, session.id).filterIsInstance<SessionChange.Snapshot>().single().snapshot
            assertTrue(snapshot.state.staged.isEmpty())
            assertEquals(2, snapshot.state.pending.size)
            val events = run(manager, input(session, "authorized", resume = batch)).all()
            assertIs<AgUiEvent.RunFinished>(events.last())
        }
    }

}
