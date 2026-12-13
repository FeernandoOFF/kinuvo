package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ViewUpdate
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionPage
import kinuvo.protocol.session.SessionPageChange
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Sessions of one Agent, newest first, whose page holds the first [limit]; [between] runs while a snapshot is being read. */
private class Sessions(private val limit: Int) {
    val all = mutableListOf<SessionInfo>()
    private val listeners = mutableListOf<() -> Unit>()
    var between: () -> Unit = {}

    fun create(id: String) {
        all.add(0, SessionInfo(SessionId(id), AgentId("a"), id))
        listeners.toList().forEach { it() }
    }

    val source = ViewSource<SessionPage, List<SessionPageChange>>(
        { listener -> listeners += listener; AutoCloseable { listeners -= listener } },
        { between().also { between = {} }; SessionPage(all.take(limit), all.size > limit) },
        SessionPage::diff,
    )
}

private suspend fun Sessions.open(): Flow<ViewUpdate> =
    assertIs<Outcome.Ok<Flow<ViewUpdate>>>(openView(SessionOperations.Sessions, JsonObject(mapOf("agentId" to JsonPrimitive("a")))) { source }).value

private fun page(update: ViewUpdate, previous: SessionPage?): SessionPage = when (update) {
    is ViewUpdate.Snapshot -> ProtocolJson.decodeFromJsonElement(SessionPage.serializer(), update.payload)
    is ViewUpdate.Delta -> previous!!.apply(ProtocolJson.decodeFromJsonElement(SessionOperations.Sessions.delta, update.payload))
}

val ViewsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("changes between subscribing and the snapshot don't replay on top of it", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val sessions = Sessions(limit = 1)
            sessions.between = { sessions.create("A"); sessions.create("B") }
            val collected = mutableListOf<ViewUpdate>()
            val job = backgroundScope.launch { sessions.open().take(2).collect { collected += it } }
            runCurrent()
            sessions.create("C")
            runCurrent()
            job.join()
            val pages = collected.runningFold(null as SessionPage?) { previous, update -> page(update, previous) }.drop(1)
            assertEquals(listOf("B"), pages[0]!!.sessions.map { it.id.value })
            assertEquals(listOf("C"), pages[1]!!.sessions.map { it.id.value })
            assertEquals(listOf(0L, 1L), collected.map { it.revision })
        }
    }

    test("a burst of changes coalesces into deltas that still land on the latest page", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val sessions = Sessions(limit = 3)
            val collected = mutableListOf<ViewUpdate>()
            backgroundScope.launch { sessions.open().collect { collected += it } }
            runCurrent()
            repeat(100) { sessions.create("s$it") }
            runCurrent()
            val last = collected.fold(null as SessionPage?) { previous, update -> page(update, previous) }
            assertEquals(SessionPage(sessions.all.take(3), hasMore = true), last)
            collected.zipWithNext().forEach { (a, b) -> assertEquals(a.revision, (b as ViewUpdate.Delta).base) }
        }
    }
}
