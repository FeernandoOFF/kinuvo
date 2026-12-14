package kinuvo.server.rpc

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.ViewEvent
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.SessionPage
import kinuvo.protocol.session.SessionPageChange
import kinuvo.protocol.session.SessionSettings
import kotlinx.serialization.builtins.ListSerializer
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val SessionPagesTest by testSuite {
    test("large UTF-8 summaries and favorites fit snapshots and replacement deltas") {
        val sessions = (0 until 200).map {
            SessionInfo(SessionId("s$it"), AgentId("agent"), "界".repeat(30_000), favorite = true)
        }
        val first = SessionPage(sessions, false, favorites = sessions, settledCount = 5).bounded()
        assertTrue(first.sessions.isNotEmpty())
        assertTrue(first.sessions.size < 200)
        assertTrue(first.hasMore)
        assertTrue(first.favorites.isNotEmpty())
        assertEquals(first.favorites.last().id, first.favoritesNextBefore)
        assertEquals(5, first.settledCount)
        assertTrue(ProtocolJson.encodeToString(SessionPage.serializer(), first).encodeToByteArray().size <= SESSION_PAGE_BYTES)
        val next = SessionPage(sessions.map { it.copy(id = SessionId("next-${it.id}")) }, false, favorites = sessions).bounded()
        val snapshot = ViewEvent("view", "epoch", 0, payload = ProtocolJson.encodeToJsonElement(SessionPage.serializer(), next))
        val delta = ViewEvent("view", "epoch", 1, 0, ProtocolJson.encodeToJsonElement(ListSerializer(SessionPageChange.serializer()), first.diff(next)!!))
        for (event in listOf(snapshot, delta)) {
            assertTrue(ProtocolJson.encodeToString(ViewEvent.serializer(), event).encodeToByteArray().size < StreamEvents.MaxFrameBytes - 1024)
        }
        assertEquals(next, first.apply(first.diff(next)!!))
    }

    test("older favorites continue within their own budget after a full recent window") {
        val recent = (130 downTo 101).map { SessionInfo(SessionId("s$it"), AgentId("agent"), "界".repeat(30_000)) }
        val favorites = (100 downTo 1).map { SessionInfo(SessionId("f$it"), AgentId("agent"), "界".repeat(30_000), favorite = true) }
        val first = SessionPage(recent, true, favorites).bounded()
        val found = first.favorites.toMutableList()
        assertEquals(found.last().id, first.favoritesNextBefore)
        var before = first.favoritesNextBefore
        while (before != null) {
            val from = favorites.indexOfFirst { it.id == before } + 1
            val page = SessionPage(favorites.drop(from).take(30), from + 30 < favorites.size).bounded()
            assertTrue(page.sessions.isNotEmpty())
            found += page.sessions
            before = page.sessions.lastOrNull()?.id.takeIf { page.hasMore }
        }
        assertEquals(favorites, found)
        val complete = first.copy(favoritesNextBefore = null)
        assertEquals(complete, first.apply(first.diff(complete)!!))
    }

    test("one oversized summary still yields a bounded page and a usable cursor") {
        val info = SessionInfo(SessionId("large"), AgentId("agent"), "Large",
            settings = SessionSettings(harnessOptions = mapOf("connection" to mapOf("option" to "x".repeat(StreamEvents.MaxFrameBytes)))))
        val page = SessionPage(listOf(info, info.copy(id = SessionId("next"))), false).bounded()
        assertEquals(listOf(info.id, SessionId("next")), page.sessions.map { it.id })
        assertTrue(ProtocolJson.encodeToString(SessionPage.serializer(), page).encodeToByteArray().size <= SESSION_PAGE_BYTES)
    }

    test("bounded small pages retain exact summaries and favorites") {
        val info = SessionInfo(SessionId("small"), AgentId("agent"), "Small", favorite = true)
        val page = SessionPage(listOf(info), false, listOf(info))
        assertEquals(page, page.bounded())
    }
}
