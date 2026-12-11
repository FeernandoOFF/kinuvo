package kinuvo.app.knowledge

import kinuvo.app.connection.*

import kinuvo.client.ConnectionState
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.knowledge.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The latest changes Agents made to the connected Server's Knowledge, newest first; null until first loaded. */
class KnowledgeRepository(internal val connection: ConnectedServer) : ServerBound {
    val changes: StateFlow<List<KnowledgeChange>?>
        field = MutableStateFlow(null)

    private val scope get() = connection.scope
    private val client get() = connection.client
    private var attached: Job? = null

    override fun attach(client: KinuvoClient) {
        clear()
        attached = scope.launch {
            launch { client.events(Api.KnowledgeChanged).collect(::put) }
            client.state.collect { if (it is ConnectionState.Connected && changes.value != null) load() }
        }
    }

    override fun detach() { clear() }

    fun load() = scope.launch {
        val loaded = catching { client?.call(KnowledgeOperations.Changes, KnowledgeChangesParams(LIMIT)) }.getOrNull() ?: return@launch
        changes.value = loaded
    }

    suspend fun search(query: String): List<NoteSummary> = call { it.call(KnowledgeOperations.Search, KnowledgeSearchParams(query)) }

    suspend fun note(ref: String): Note = call { it.call(KnowledgeOperations.GetNote, NoteRef(ref)) }

    suspend fun undo(changeId: String): KnowledgeChange = connection.run { call { it.call(KnowledgeOperations.Undo, KnowledgeChangeRef(changeId)) }.also { put(it) } }

    private fun put(change: KnowledgeChange) {
        changes.update { all -> all?.let { (listOf(change) + it.filterNot { c -> c.id == change.id }).sortedByDescending { c -> c.at }.take(LIMIT) } }
    }

    private suspend fun <T> call(block: suspend (KinuvoClient) -> T): T =
        connection.call(block)

    private fun clear() {
        attached?.cancel()
        changes.value = null
    }

    private companion object {
        const val LIMIT = 100
    }
}
