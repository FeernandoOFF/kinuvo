package kinuvo.app.connection

import kinuvo.client.KinuvoClient
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter

/** State tied to one Server: [ConnectedServer] attaches it on activate and detaches it on close. */
interface ServerBound {
    fun attach(client: KinuvoClient) {}
    fun detach()
}

/** Load each observer once, then refresh only when subscriptions were lost. */
internal suspend fun KinuvoClient.refreshes(refresh: suspend () -> Unit) {
    var initial = true
    streamOpenings.filter { it != null && (initial || !it.opened.resumed) }.collectLatest {
        initial = false
        refresh()
    }
}
