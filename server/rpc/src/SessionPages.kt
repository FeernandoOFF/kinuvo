package kinuvo.server.rpc

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.SessionPage
import kinuvo.protocol.session.SessionSettings

// Two bounded pages must also fit when a delta replaces every summary, including favorites.
internal const val SESSION_PAGE_BYTES = (StreamEvents.MaxFrameBytes - 64 * 1024) / 2

internal fun SessionPage.bounded(): SessionPage {
    var remaining = SESSION_PAGE_BYTES - 1024
    fun fit(items: List<SessionInfo>): List<SessionInfo> = buildList {
        for (original in items) {
            var info = original
            var size = ProtocolJson.encodeToString(SessionInfo.serializer(), info).encodeToByteArray().size + 1
            if (size > SESSION_PAGE_BYTES - 1024) {
                info = original.copy(title = original.title.take(1024), settings = SessionSettings(),
                    routine = original.routine?.let { it.copy(name = it.name.take(1024)) },
                    workflow = original.workflow?.let { it.copy(name = it.name.take(1024)) }, task = original.task?.take(1024))
                size = ProtocolJson.encodeToString(SessionInfo.serializer(), info).encodeToByteArray().size + 1
            }
            if (size > remaining) break
            add(info)
            remaining -= size
        }
    }
    val window = fit(sessions)
    val pinned = fit(favorites)
    return copy(sessions = window, hasMore = hasMore || window.size < sessions.size, favorites = pinned)
}
