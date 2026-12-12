package kinuvo.app.workflow

import kinuvo.protocol.session.SessionOperations
import kinuvo.app.connection.ServerBound
import kinuvo.app.connection.ConnectedServer
import kinuvo.app.connection.catching
import kinuvo.client.ConnectionState
import kinuvo.client.KinuvoClient
import kinuvo.protocol.Api
import kinuvo.protocol.approval.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.capability.CapabilitiesParams
import kinuvo.protocol.workflow.*
import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class WorkflowsState(val workflows: List<Workflow> = emptyList(), val runs: Map<WorkflowId, List<WorkflowRun>> = emptyMap(),
    val loading: Boolean = false, val error: String? = null)

class WorkflowRepository(internal val connection: ConnectedServer) : ServerBound {
    val state: StateFlow<WorkflowsState>
        field = MutableStateFlow(WorkflowsState())
    private var revision = 0L
    private val requested = mutableSetOf<WorkflowId>()
    private var attached: Job? = null
    private var loading: Job? = null

    override fun attach(client: KinuvoClient) {
        attached?.cancel()
        attached = connection.scope.launch {
            launch { client.events(Api.WorkflowsChanged).collect { workflows -> revision++; state.update { it.copy(workflows = workflows) } } }
            launch { client.events(Api.WorkflowRunChanged).collect { run ->
                state.update { it.copy(runs = it.runs + (run.workflowId to (it.runs[run.workflowId].orEmpty().filterNot { it.id == run.id } + run).sortedByDescending { it.startedAt })) }
            } }
            client.state.collect { if (it is ConnectionState.Connected) load() }
        }
    }

    override fun detach() {
        attached?.cancel(); loading?.cancel(); requested.clear(); state.value = WorkflowsState()
    }

    fun load(id: WorkflowId? = null) {
        id?.let { requested += it }
        loading?.cancel()
        loading = connection.scope.launch {
            state.update { it.copy(loading = true, error = null) }
            catching {
                connection.call { client ->
                    val version = revision
                    val workflows = client.call(WorkflowOperations.List, Unit)
                    val histories = requested.toList().filter { id -> workflows.any { it.id == id } }.associateWith { client.call(WorkflowOperations.Runs, it) }
                    state.update { it.copy(workflows = if (version == revision) workflows else it.workflows, runs = it.runs + histories, loading = false) }
                }
            }.onFailure { error -> state.update { it.copy(loading = false, error = error.message) } }
        }
    }

    suspend fun save(workflow: Workflow, create: Boolean = false): Workflow = connection.call {
        val saved = it.call(if (create) WorkflowOperations.Create else WorkflowOperations.Update, workflow)
        revision++
        state.update { data -> data.copy(workflows = data.workflows.filterNot { it.id == saved.id } + saved) }
        saved
    }
    suspend fun models() = connection.config.models()
    suspend fun tools(agent: AgentId): List<String> = connection.call { it.call(SessionOperations.Capabilities, CapabilitiesParams(agent)).tools.map { tool -> tool.id } }
    suspend fun run(id: WorkflowId, input: JsonObject = JsonObject(emptyMap())) = connection.call { it.call(WorkflowOperations.Run, RunWorkflowParams(id, input)) }
    suspend fun retry(id: WorkflowRunId) = connection.call { it.call(WorkflowOperations.RetryRun, id) }
    suspend fun cancel(id: WorkflowRunId) = connection.call { it.call(WorkflowOperations.Cancel, id) }
    suspend fun delete(id: WorkflowId) = connection.call { it.call(WorkflowOperations.Delete, id) }
    suspend fun approve(step: StepRun, allow: Boolean): Boolean = connection.call {
        it.call(SessionOperations.Respond, RespondParams(requireNotNull(step.sessionId), requireNotNull(step.interactionId),
            InteractionAnswer.Approval(if (allow) ApprovalDecision.AllowOnce else ApprovalDecision.Deny())))
    }
}
