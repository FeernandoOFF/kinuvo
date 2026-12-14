package kinuvo.providers.codex

import kinuvo.sources.system
import kinuvo.sources.Sources
import kinuvo.providers.codex.CodexLiveCallsTestFixture.Requests
import kinuvo.providers.codex.CodexLiveCallsTestFixture.FakeSideband

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kinuvo.server.plugin.Keychain
import kinuvo.server.plugin.ReplyKind
import kinuvo.server.plugin.LiveCallEvent
import kinuvo.server.plugin.LiveCallException
import kinuvo.server.plugin.LiveCallUnavailable
import kinuvo.server.plugin.VoiceContext
import kinuvo.server.plugin.VoiceMessage
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

private class CodexLiveCallsTestFixture {
    val auth = CodexAuth(Sources.system(), store = object : Keychain {
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"exp":${(Clock.System.now() + 1.hours).epochSeconds}}""".toByteArray())
        var token: String? = """{"auth_mode":"chatgpt","tokens":{"id_token":"id","access_token":"h.$payload.s","refresh_token":"r","account_id":"acct"}}"""
        override val name = "test"
        override suspend fun read() = token
        override suspend fun write(token: String) { this.token = token }
        override suspend fun delete() { token = null }
    })
    val context = VoiceContext("Speak for Ada.", listOf(VoiceMessage(true, "hello"), VoiceMessage(false, "hi")))

    class Requests {
        val seen = mutableListOf<io.ktor.client.request.HttpRequestData>()
        val bodies = mutableListOf<String>()
    }

    fun provider(requests: Requests, status: HttpStatusCode = HttpStatusCode.Created, body: String = "answer-sdp", location: String? = "https://chatgpt.com/backend-api/codex/realtime/calls/rtc_123") =
        CodexLiveCalls(auth, HttpClient(MockEngine { request ->
            requests.seen += request
            requests.bodies += String(request.body.toByteArray())
            respond(body, status, if (location != null) headersOf(HttpHeaders.Location, location) else headersOf())
        }))

    fun keychain(text: String?) = object : Keychain {
        override val name = "test"
        override suspend fun read() = text
        override suspend fun write(token: String) {}
        override suspend fun delete() {}
    }

    class FakeSideband : Sidebands {
        val frames = Channel<String>(Channel.UNLIMITED)
        val sent = Channel<String>(Channel.UNLIMITED)
        var url: String? = null
        var tokens: CodexTokens? = null
        override suspend fun connect(url: String, tokens: CodexTokens, session: String, block: suspend (Sideband) -> Unit) {
            this.url = url; this.tokens = tokens
            block(object : Sideband {
                override val incoming: Flow<String> = frames.receiveAsFlow()
                override suspend fun send(text: String) { sent.send(text) }
            })
        }
    }

    suspend fun kotlinx.coroutines.CoroutineScope.running(fake: FakeSideband, events: MutableList<LiveCallEvent>, delegations: CompletableDeferred<Unit>? = null): Pair<CodexLiveCall, kotlinx.coroutines.Job> {
        val call = CodexLiveCall("rtc_1", "session", auth, "wss://sideband/rtc_1", fake)
        val job = launch { call.run { events += it; if (it is LiveCallEvent.Delegation) delegations?.complete(Unit) } }
        return call to job
    }

    suspend fun kotlinx.coroutines.test.TestScope.connected(fake: FakeSideband): Pair<CodexLiveCall, kotlinx.coroutines.Job> {
        val call = CodexLiveCall("rtc_1", "session", auth, "wss://sideband/rtc_1", fake, holdMillis = 1_000, nudgeMillis = 500)
        val job = launch { call.run {} }
        runCurrent()
        return call to job
    }

    fun FakeSideband.drain(): List<JsonObject> = buildList { while (true) add(Json.parseToJsonElement(sent.tryReceive().getOrNull() ?: break).jsonObject) }

    fun JsonObject.channel() = getValue("channel").jsonPrimitive.content

    suspend fun FakeSideband.close(job: kotlinx.coroutines.Job) { frames.send("""{"type":"session.closed"}"""); job.join() }
}

val CodexLiveCallsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { CodexLiveCallsTestFixture() } asContextForEach {
        test("start creates the call from the devices offer", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val requests = Requests()
                    val start = provider(requests).start(context, "device-offer")
                    assertEquals("answer-sdp", start.answerSdp)
                    val request = requests.seen.single()
                    assertEquals("https://chatgpt.com/backend-api/codex/realtime/calls?intent=quicksilver&architecture=avas", request.url.toString())
                    assertTrue(request.headers[HttpHeaders.Authorization]!!.startsWith("Bearer h."))
                    assertEquals("acct", request.headers["chatgpt-account-id"])
                    assertEquals("quicksilver=v2", request.headers["OpenAI-Alpha"])
                    assertEquals("kinuvo", request.headers["originator"])
                    assertEquals(request.headers["session-id"], request.headers["x-session-id"])
                    val body = Json.parseToJsonElement(requests.bodies.single()).jsonObject
                    assertEquals("device-offer", body.getValue("sdp").jsonPrimitive.content)
                    val session = body.getValue("session").jsonObject
                    assertEquals("gpt-live-1-codex", session.getValue("model").jsonPrimitive.content)
                    assertEquals("Speak for Ada.", session.getValue("instructions").jsonPrimitive.content)
                    assertEquals("cove", session.getValue("audio").jsonObject.getValue("output").jsonObject.getValue("voice").jsonPrimitive.content)
                    assertEquals("client", session.getValue("delegation").jsonObject.getValue("type").jsonPrimitive.content)
                    val items = session.getValue("initial_items").jsonArray.map { it.jsonObject }
                    assertEquals(listOf("user", "assistant"), items.map { it.getValue("role").jsonPrimitive.content })
                    assertEquals(listOf("input_text", "output_text"), items.map { it.getValue("content").jsonArray.single().jsonObject.getValue("type").jsonPrimitive.content })
                }
            }
        }

        test("the call id comes from the location header") {
            with(it) {
                assertEquals("rtc_123", CodexLiveCalls.callId("https://chatgpt.com/backend-api/codex/realtime/calls/rtc_123"))
                assertEquals("rtc_123", CodexLiveCalls.callId("/v1/realtime/calls/rtc_123/?x=1"))
                assertNull(CodexLiveCalls.callId(null))
                assertNull(CodexLiveCalls.callId("/"))
            }
        }

        test("start fails without a location", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertFailsWith<LiveCallException> { provider(Requests(), location = null).start(context, "offer") }
                }
            }
        }

        test("start failures are worded for the device", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    suspend fun message(status: HttpStatusCode, body: String) = assertFailsWith<LiveCallException> { provider(Requests(), status, body).start(context, "offer") }.message
                    assertEquals("ChatGPT's usage limit is reached. It resets in 49 minutes.", message(HttpStatusCode.TooManyRequests, """{"error":{"type":"usage_limit_reached","resets_in_seconds":2940}}"""))
                    assertEquals("ChatGPT is busy. Try again in a moment.", message(HttpStatusCode.TooManyRequests, "{}"))
                    assertEquals("Couldn't start the call (HTTP 500).", message(HttpStatusCode.InternalServerError, "<html>"))
                }
            }
        }

        test("signed out owners are not available", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val signedOut = CodexAuth(Sources.system(), store = object : Keychain {
                        override val name = "empty"
                        override suspend fun read(): String? = null
                        override suspend fun write(token: String) {}
                        override suspend fun delete() {}
                    })
                    assertEquals(false, CodexLiveCalls(signedOut, HttpClient(MockEngine { respond("") })).available())
                    assertEquals(true, provider(Requests()).available())
                }
            }
        }

        test("only the codex login offers calls and a browser sign in says which sign in fixes it", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val codex = provider(Requests())
                    assertEquals(true, codex.available())
                    assertNull(codex.unavailable())

                    val browser = CodexLiveCalls(CodexAuth(Sources.system(), store = keychain("""{"siwc":{"selected":true,"access_token":"siwc-access","refresh_token":"r","expires_at":4102444800,"scope":"chatgpt.tokens.use.direct"}}""")), HttpClient(MockEngine { respond("") }))
                    assertEquals(false, browser.available())
                    assertEquals(LiveCallUnavailable(DEVICE_CODE_REASON, "codex"), browser.unavailable())

                    val signedOut = CodexLiveCalls(CodexAuth(Sources.system(), store = keychain(null)), HttpClient(MockEngine { respond("") }))
                    assertEquals(false, signedOut.available())
                    assertNull(signedOut.unavailable())
                }
            }
        }

        test("an access enforcement rejection points at the device code sign in", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val requests = Requests()
                    val message = assertFailsWith<LiveCallException> {
                        provider(requests, HttpStatusCode.Unauthorized, """{"error":{"type":"rejected_by_access_enforcement","code":"no_matching_rule"}}""", null).start(context, "offer")
                    }.message
                    assertEquals(NEEDS_DEVICE_CODE, message)
                    assertEquals(1, requests.seen.size)
                }
            }
        }

        test("sideband events become call events", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val events = mutableListOf<LiveCallEvent>()
                    val (_, job) = running(fake, events)
                    fake.frames.send("""{"type":"session.input_audio.append","audio":"AAAA"}""")
                    fake.frames.send("""{"type":"session.output_audio.delta","delta":"AAAA"}""")
                    fake.frames.send("""{"type":"turn.created","turn":{"id":"t1","role":"user"}}""")
                    fake.frames.send("""{"type":"input_transcript.added","item":{"text":"Hello "}}""")
                    fake.frames.send("""{"type":"input_transcript.added","item":{"text":"there"}}""")
                    fake.frames.send("""{"type":"turn.done","turn":{"id":"t1","role":"user","transcript":" Hello there "}}""")
                    fake.frames.send("""{"type":"turn.created","turn":{"id":"t2","role":"assistant"}}""")
                    fake.frames.send("""{"type":"output_transcript.added","item":{"text":"Hi"}}""")
                    fake.frames.send("""{"type":"turn.done","turn":{"id":"t2","role":"assistant","transcript":"Hi!"}}""")
                    fake.frames.send("""{"type":"delegation.created","item":{"id":"d1","content":[{"type":"input_text","text":"check "},{"type":"input_text","text":"the weather"}]}}""")
                    fake.frames.send("""{"type":"delegation.created","item":{"id":"d2","target":"server","content":[{"type":"input_text","text":"ignored"}]}}""")
                    fake.frames.send("not json")
                    fake.frames.send("""{"type":"session.closed"}""")
                    job.join()
                    assertEquals(listOf(
                        LiveCallEvent.Ready,
                        LiveCallEvent.Listening,
                        LiveCallEvent.Transcript("t1", "Hello", user = true, final = false),
                        LiveCallEvent.Transcript("t1", "Hello there", user = true, final = false),
                        LiveCallEvent.Transcript("t1", "Hello there", user = true),
                        LiveCallEvent.Speaking,
                        LiveCallEvent.Transcript("t2", "Hi", user = false, final = false),
                        LiveCallEvent.Transcript("t2", "Hi!", user = false),
                        LiveCallEvent.Listening,
                        LiveCallEvent.Delegation("d1", "check the weather"),
                    ), events)
                    assertEquals("wss://sideband/rtc_1", fake.url)
                }
            }
        }

        test("disposal closes the provider call without run and is terminal", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val call = CodexLiveCall("rtc_1", "session", auth, "wss://sideband/rtc_1", fake)
                    call.end()
                    assertTrue(fake.sent.tryReceive().isFailure, "end alone has no sender before run")
                    call.dispose()
                    assertEquals("wss://sideband/rtc_1", fake.url)
                    assertEquals("session.close", fake.drain().single().getValue("type").jsonPrimitive.content)
                    call.dispose()
                    call.run { error("a disposed call must not run") }
                    assertTrue(fake.sent.tryReceive().isFailure)
                }
            }
        }

        test("disposal closes the provider call after run is cancelled", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val (call, job) = connected(fake)
                    job.cancelAndJoin()
                    call.dispose()
                    assertEquals("session.close", fake.drain().single().getValue("type").jsonPrimitive.content)
                }
            }
        }

        test("controls are sent over the sideband", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val (call, job) = running(fake, mutableListOf())
                    call.reply("d1", "Checking the forecast", ReplyKind.Progress)
                    call.reply("d1", "Sunny", ReplyKind.Final)
                    call.notify("The build finished")
                    call.pause()
                    call.resume()
                    call.end()
                    suspend fun next(): JsonObject = Json.parseToJsonElement(fake.sent.receive()).jsonObject
                    assertEquals("""{"type":"delegation.context.append","delegation_item_id":"d1","channel":"commentary","content":[{"type":"input_text","text":"Checking the forecast"}]}""", next().toString())
                    assertEquals("""{"type":"delegation.context.append","delegation_item_id":"d1","channel":"speakable","content":[{"type":"input_text","text":"Sunny"}]}""", next().toString())
                    assertEquals("""{"type":"session.context.append","channel":"speakable","content":[{"type":"input_text","text":"The build finished"}]}""", next().toString())
                    assertEquals("input_audio.pause", next().getValue("type").jsonPrimitive.content)
                    assertEquals("input_audio.resume", next().getValue("type").jsonPrimitive.content)
                    assertEquals("session.close", next().getValue("type").jsonPrimitive.content)
                    fake.frames.send("""{"type":"session.closed"}""")
                    job.join()
                }
            }
        }

        test("long replies are split under the context limit", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val (call, job) = running(fake, mutableListOf())
                    call.reply("d1", "a".repeat(1200), ReplyKind.Final)
                    val texts = List(3) { Json.parseToJsonElement(fake.sent.receive()).jsonObject.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content }
                    assertEquals(listOf(500, 500, 200), texts.map { it.length })
                    fake.frames.send("""{"type":"session.closed"}""")
                    job.join()
                }
            }
        }

        test("an answer waits for an open turn to end and is then spoken", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val (call, job) = connected(fake)
                    fake.frames.send("""{"type":"turn.created","turn":{"id":"t1","role":"assistant"}}""")
                    runCurrent()
                    call.reply("d1", "Sunny", ReplyKind.Final)
                    runCurrent()
                    assertEquals(emptyList(), fake.drain())
                    fake.frames.send("""{"type":"turn.done","turn":{"id":"t1","role":"assistant","transcript":"Let me check"}}""")
                    runCurrent()
                    val sent = fake.drain().single()
                    assertEquals("delegation.context.append", sent.getValue("type").jsonPrimitive.content)
                    assertEquals("speakable", sent.channel())
                    fake.frames.send("""{"type":"turn.created","turn":{"id":"t2","role":"assistant"}}""")
                    fake.close(job)
                }
            }
        }

        test("an answer waits for the users turn too", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val (call, job) = connected(fake)
                    fake.frames.send("""{"type":"turn.created","turn":{"id":"u1","role":"user"}}""")
                    runCurrent()
                    call.reply("d1", "one", ReplyKind.Final)
                    call.reply("d2", "two", ReplyKind.Final)
                    runCurrent()
                    assertEquals(emptyList(), fake.drain())
                    fake.frames.send("""{"type":"turn.done","turn":{"id":"u1","role":"user","transcript":"hm"}}""")
                    runCurrent()
                    assertEquals(listOf("d1", "d2"), fake.drain().map { it.getValue("delegation_item_id").jsonPrimitive.content })
                    fake.close(job)
                }
            }
        }

        test("a turn that never ends does not hold the answer back forever", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val (call, job) = connected(fake)
                    fake.frames.send("""{"type":"turn.created","turn":{"id":"t1","role":"assistant"}}""")
                    runCurrent()
                    call.reply("d1", "Sunny", ReplyKind.Final)
                    advanceTimeBy(999)
                    assertEquals(emptyList(), fake.drain())
                    advanceTimeBy(2)
                    assertEquals(listOf("speakable"), fake.drain().map { it.channel() })
                    fake.close(job)
                }
            }
        }

        test("approvals and questions are spoken at once without a nudge", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val (call, job) = connected(fake)
                    fake.frames.send("""{"type":"turn.created","turn":{"id":"t1","role":"assistant"}}""")
                    runCurrent()
                    call.reply("d1", "Approve on screen", ReplyKind.Prompt)
                    runCurrent()
                    assertEquals(listOf("speakable"), fake.drain().map { it.channel() })
                    advanceTimeBy(60_000)
                    assertEquals(emptyList(), fake.drain())
                    fake.close(job)
                }
            }
        }

        test("a model that stays silent after the answer is nudged once", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val (call, job) = connected(fake)
                    call.reply("d1", "Sunny", ReplyKind.Final)
                    runCurrent()
                    assertEquals(listOf("delegation.context.append"), fake.drain().map { it.getValue("type").jsonPrimitive.content })
                    advanceTimeBy(499)
                    assertEquals(emptyList(), fake.drain())
                    advanceTimeBy(2)
                    val nudge = fake.drain().single()
                    assertEquals("session.context.append", nudge.getValue("type").jsonPrimitive.content)
                    assertEquals("speakable", nudge.channel())
                    advanceTimeBy(60_000)
                    assertEquals(emptyList(), fake.drain())
                    fake.close(job)
                }
            }
        }

        test("a model that speaks the answer is not nudged", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val (call, job) = connected(fake)
                    call.reply("d1", "Sunny", ReplyKind.Final)
                    runCurrent()
                    fake.drain()
                    advanceTimeBy(300)
                    fake.frames.send("""{"type":"turn.created","turn":{"id":"t3","role":"assistant"}}""")
                    runCurrent()
                    advanceTimeBy(60_000)
                    assertEquals(emptyList(), fake.drain())
                    fake.close(job)
                }
            }
        }

        test("progress is commentary even while a turn is open", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val (call, job) = connected(fake)
                    fake.frames.send("""{"type":"turn.created","turn":{"id":"t1","role":"assistant"}}""")
                    runCurrent()
                    call.reply("d1", "Still going", ReplyKind.Progress)
                    runCurrent()
                    assertEquals(listOf("commentary"), fake.drain().map { it.channel() })
                    advanceTimeBy(60_000)
                    assertEquals(emptyList(), fake.drain())
                    fake.close(job)
                }
            }
        }

        test("a long answer goes out in order on the speakable channel", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val (call, job) = connected(fake)
                    call.reply("d1", "a".repeat(500) + "b".repeat(500) + "c", ReplyKind.Final)
                    runCurrent()
                    val chunks = fake.drain()
                    assertEquals(listOf("a", "b", "c"), chunks.map { it.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content.first().toString() })
                    assertEquals(setOf("speakable"), chunks.map { it.channel() }.toSet())
                    fake.close(job)
                }
            }
        }

        test("a sideband that closes without an end is a dropped call", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val call = CodexLiveCall("rtc_1", "session", auth, "wss://sideband/rtc_1", fake)
                    fake.frames.close()
                    assertEquals("The call dropped.", assertFailsWith<LiveCallException> { call.run {} }.message)
                }
            }
        }

        test("an end requested by us ends the call cleanly", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val call = CodexLiveCall("rtc_1", "session", auth, "wss://sideband/rtc_1", fake)
                    call.end()
                    fake.frames.close()
                    call.run {}
                }
            }
        }

        test("only errors that end the session fail the call", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val call = CodexLiveCall("rtc_1", "session", auth, "wss://sideband/rtc_1", fake)
                    fake.frames.send("""{"type":"error","error":{"type":"invalid_request_error","code":"bad_event","message":"nope"}}""")
                    fake.frames.send("""{"type":"error","error":{"type":"server_error","message":"Overloaded"}}""")
                    assertEquals("Overloaded", assertFailsWith<LiveCallException> { call.run {} }.message)
                }
            }
        }

        test("audio echoes are not parsed", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fake = FakeSideband()
                    val events = mutableListOf<LiveCallEvent>()
                    val (_, job) = running(fake, events)
                    repeat(1000) { fake.frames.send("""{"type":"session.output_audio.delta","delta":"${"A".repeat(2000)}"}""") }
                    fake.frames.send("""{"type":"session.closed"}""")
                    job.join()
                    assertEquals(listOf<LiveCallEvent>(LiveCallEvent.Ready), events)
                }
            }
        }
    }
}
