package kinuvo.app.connection

import kinuvo.client.KinuvoClient
import kinuvo.client.ConnectionState
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter

/** State tied to one Server: [ConnectedServer] attaches it on activate and detaches it on close. */
interface ServerBound {
    fun attach(client: KinuvoClient) {}
    fun detach()
}

/** Refresh family read models only when subscriptions were lost, retaining them on resume. */
internal suspend fun KinuvoClient.refreshes(refresh: suspend () -> Unit) {
    val openings = streamOpenings
    if (openings == null) state.collectLatest { if (it is ConnectionState.Connected) refresh() }
    else openings.filter { it != null && !it.opened.resumed }.collectLatest { refresh() }
}
