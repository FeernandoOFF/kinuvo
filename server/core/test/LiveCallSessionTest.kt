package kinuvo.server

import kinuvo.testing.testClock

import kinuvo.server.LiveCallSessionTestFixture.Call
import kinuvo.server.LiveCallSessionTestFixture.Replies

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.VoiceTurn
import kinuvo.protocol.voice.LiveCallPhase
import kinuvo.protocol.voice.LiveCallUpdate
import kinuvo.protocol.voice.LivePeerState
import kinuvo.server.plugin.AgentProgress
import kinuvo.server.plugin.ReplyKind
import kinuvo.server.plugin.LiveCall
import kinuvo.server.plugin.LiveCallEvent
import kinuvo.server.plugin.LiveCallException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class LiveCallSessionTestFixture {
    class Call(val failure: LiveCallException? = null) : LiveCall {
        var ran = false
        var disposed = false
        val finished = CompletableDeferred<Unit>()
        override suspend fun run(onEvent: suspend (LiveCallEvent) -> Unit) {
            ran = true
            onEvent(LiveCallEvent.Ready)
            failure?.let { throw it }
            finished.await()
        }
        override suspend fun reply(id: String, text: String, kind: ReplyKind) {}
        override suspend fun notify(text: String) {}
        override suspend fun pause() {}
        override suspend fun resume() {}
        override suspend fun end() { finished.complete(Unit) }
        override suspend fun dispose() { disposed = true; finished.complete(Unit) }
    }

    class Replies : LiveCall {
        val events = Channel<LiveCallEvent>(Channel.UNLIMITED)
        val replies = mutableListOf<Triple<String, String, ReplyKind>>()
        override suspend fun run(onEvent: suspend (LiveCallEvent) -> Unit) { for (event in events) onEvent(event) }
        override suspend fun reply(id: String, text: String, kind: ReplyKind) { replies += Triple(id, text, kind) }
        override suspend fun notify(text: String) {}
        override suspend fun pause() {}
        override suspend fun resume() {}
        override suspend fun end() { events.close() }
        override suspend fun dispose() { events.close() }
    }
}

val LiveCallSessionTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { LiveCallSessionTestFixture() } asContextForEach {
        test("a call the device never attaches ends with an error", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val call = Call()
                    val updates = mutableListOf<LiveCallUpdate>()
                    val session = LiveCallSession(call, this, { updates += it; true }, { _, _ -> "" }, attachTimeoutMillis = 1_000, wallClock = testClock)
                    session.start()
                    advanceTimeBy(999)
                    runCurrent()
                    assertTrue(session.active)
                    advanceTimeBy(2)
                    runCurrent()
                    assertFalse(session.active)
                    assertFalse(call.ran)
                    assertTrue(call.disposed)
                    assertEquals(listOf<LiveCallUpdate>(LiveCallUpdate.Ended(session.id, "The call never connected.")), updates)
                }
            }
        }

        test("shutdown between attachment and start disposes the provider call", testConfig = TestConfig.testScope(true)) {
            with(it.testScope) {
                val call = Call()
                val owner = Job()
                val scope = CoroutineScope(coroutineContext + owner)
                val attached = CompletableDeferred<LiveCallSession>()
                val resumeStart = CompletableDeferred<Unit>()
                val starting = async {
                    val session = LiveCallSession(call, scope, { true }, { _, _ -> "" }, wallClock = testClock)
                    attached.complete(session)
                    resumeStart.await()
                    session.start()
                }
                val session = attached.await()
                session.close()
                owner.cancelAndJoin()
                resumeStart.complete(Unit)
                starting.await()
                runCurrent()
                assertFalse(call.ran)
                assertTrue(call.disposed)
                assertFalse(session.active)
            }
        }

        test("closing before start disposes the call even while its scope stays active", testConfig = TestConfig.testScope(true)) {
            with(it.testScope) {
                val call = Call()
                val session = LiveCallSession(call, this, { true }, { _, _ -> "" }, wallClock = testClock)
                session.close()
                session.start()
                runCurrent()
                assertFalse(call.ran)
                assertTrue(call.disposed)
            }
        }

        test("the providers failure ends the call with its message", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val updates = mutableListOf<LiveCallUpdate>()
                    val session = LiveCallSession(Call(LiveCallException("The call dropped.")), this, { updates += it; true }, { _, _ -> "" }, wallClock = testClock)
                    session.start()
                    session.peer(LivePeerState.Connecting)
                    runCurrent()
                    assertEquals(listOf(LiveCallUpdate.Phase(session.id, LiveCallPhase.Listening), LiveCallUpdate.Ended(session.id, "The call dropped.")), updates)
                }
            }
        }

        test("a closed peer ends the call without an error", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val updates = mutableListOf<LiveCallUpdate>()
                    val session = LiveCallSession(Call(), this, { updates += it; true }, { _, _ -> "" }, wallClock = testClock)
                    session.start()
                    session.peer(LivePeerState.Connected)
                    runCurrent()
                    session.peer(LivePeerState.Closed)
                    runCurrent()
                    assertEquals(LiveCallUpdate.Ended(session.id), updates.last())
                    assertFalse(session.active)
                }
            }
        }

        test("a device that stops receiving ends the call", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val call = Call()
                    val session = LiveCallSession(call, this, { it !is LiveCallUpdate.Phase }, { _, _ -> "" }, wallClock = testClock)
                    session.start()
                    session.peer(LivePeerState.Connecting)
                    runCurrent()
                    assertFalse(session.active)
                }
            }
        }

        test("a failure saving the transcript still ends the call with an error", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val updates = mutableListOf<LiveCallUpdate>()
                    var released = false
                    val call = object : LiveCall {
                        override suspend fun run(onEvent: suspend (LiveCallEvent) -> Unit) { onEvent(LiveCallEvent.Transcript("u1", "hello", true)) }
                        override suspend fun reply(id: String, text: String, kind: ReplyKind) {}
                        override suspend fun notify(text: String) {}
                        override suspend fun pause() {}
                        override suspend fun resume() {}
                        override suspend fun end() {}
                        override suspend fun dispose() {}
                    }
                    val session = LiveCallSession(call, this, { updates += it; true }, { _, _ -> "" }, { error("store unavailable") }, { AutoCloseable { released = true } }, wallClock = testClock)
                    session.start()
                    session.peer(LivePeerState.Connecting)
                    runCurrent()
                    assertTrue(released)
                    assertFalse(session.active)
                    assertEquals(LiveCallUpdate.Ended(session.id, "The call transcript couldn't be saved."), updates.last())
                    assertEquals(1, updates.count { it is LiveCallUpdate.Ended })
                }
            }
        }

        test("the call is no longer active when its end is announced", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var activeAtEnd: Boolean? = null
                    lateinit var session: LiveCallSession
                    session = LiveCallSession(Call(), this, { if (it is LiveCallUpdate.Ended) activeAtEnd = session.active; true }, { _, _ -> "" }, wallClock = testClock)
                    session.start()
                    session.peer(LivePeerState.Connecting)
                    runCurrent()
                    session.peer(LivePeerState.Closed)
                    runCurrent()
                    assertEquals(false, activeAtEnd)
                }
            }
        }

        test("progress stays off the call and the answer is final", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val call = Replies()
                    val session = LiveCallSession(call, this, { true }, { _, progress -> progress(AgentProgress.Text("half way")); "done" }, wallClock = testClock)
                    session.start()
                    session.peer(LivePeerState.Connecting)
                    call.events.send(LiveCallEvent.Delegation("d1", "task"))
                    runCurrent()
                    assertEquals(listOf(Triple("d1", "done", ReplyKind.Final)), call.replies)
                    session.end()
                    runCurrent()
                }
            }
        }

        test("approvals and questions are spoken", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val call = Replies()
                    val session = LiveCallSession(call, this, { true }, { _, progress ->
                        progress(AgentProgress.ApprovalRequested("shell", "rm build"))
                        progress(AgentProgress.Question("Which file?"))
                        "done"
                    }, wallClock = testClock)
                    session.start()
                    session.peer(LivePeerState.Connecting)
                    call.events.send(LiveCallEvent.Delegation("d1", "task"))
                    runCurrent()
                    assertEquals(listOf(ReplyKind.Prompt, ReplyKind.Prompt, ReplyKind.Final), call.replies.map { it.third })
                    session.end()
                    runCurrent()
                }
            }
        }

        test("a task that finishes after the call ended speaks nothing", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val call = Replies()
                    val finish = CompletableDeferred<String>()
                    val session = LiveCallSession(call, this, { true }, { _, _ -> finish.await() }, wallClock = testClock)
                    session.start()
                    session.peer(LivePeerState.Connecting)
                    call.events.send(LiveCallEvent.Delegation("d1", "task"))
                    runCurrent()
                    session.peer(LivePeerState.Closed)
                    runCurrent()
                    assertFalse(session.active)
                    finish.complete("late answer")
                    runCurrent()
                    assertEquals(emptyList(), call.replies)
                }
            }
        }

        test("what was said before a delegation is saved before it so the session reads in order", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val call = Replies()
                    val saved = mutableListOf<SessionEntry.VoiceCall>()
                    val session = LiveCallSession(call, this, { true }, { _, _ -> "done" }, { saved += it }, wallClock = testClock)
                    session.start()
                    session.peer(LivePeerState.Connecting)
                    call.events.send(LiveCallEvent.Transcript("t1", "build me a page", user = true))
                    call.events.send(LiveCallEvent.Delegation("d1", "build a page"))
                    call.events.send(LiveCallEvent.Transcript("t2", "It is ready", user = false))
                    runCurrent()
                    assertEquals(listOf(listOf(VoiceTurn(true, "build me a page"))), saved.map { it.turns })
                    session.end()
                    runCurrent()
                    assertEquals(listOf(listOf(VoiceTurn(true, "build me a page")), listOf(VoiceTurn(false, "It is ready"))), saved.map { it.turns })
                    assertEquals(saved.size, saved.map { it.id }.toSet().size)
                    assertEquals(session.id, saved.first().id)
                }
            }
        }
    }
}
