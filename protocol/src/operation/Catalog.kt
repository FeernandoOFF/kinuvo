package kinuvo.protocol.operation

import kinuvo.protocol.Api
import kinuvo.protocol.EventStream
import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.artifact.ArtifactOperations
import kinuvo.protocol.board.TaskOperations
import kinuvo.protocol.browser.BrowserOperations
import kinuvo.protocol.computer.ComputerOperations
import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.knowledge.KnowledgeOperations
import kinuvo.protocol.mcp.McpOperations
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.protocol.routine.RoutineOperations
import kinuvo.protocol.secret.SecretOperations
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.session.AttachmentOperations
import kinuvo.protocol.service.ServiceOperations
import kinuvo.protocol.skill.SkillOperations
import kinuvo.protocol.surface.SurfaceOperations
import kinuvo.protocol.team.TeamOperations
import kinuvo.protocol.voice.VoiceOperations
import kinuvo.protocol.workflow.WorkflowOperations

/** Every operation a Server binds, by family. A plugin's operations join the runtime catalog as descriptors. */
object Catalog {
    val families: List<OperationFamily<*>> = listOf(KnowledgeOperations, WorkflowOperations, TaskOperations, RoutineOperations, TeamOperations, ArtifactOperations, ScreenOperations, SecretOperations, VoiceOperations, SkillOperations, McpOperations, ProviderOperations, AgentOperations, ComputerOperations, BrowserOperations, DeviceOperations, ServiceOperations, AttachmentOperations, SurfaceOperations, ExecutionOperations, SessionOperations, ChatOperations)
    val operations: List<Operation<*, *>> get() = families.flatMap { it.operations }
    val descriptors: List<OperationDescriptor> get() = operations.map { it.descriptor }
    val events: List<Event<*>> get() = families.flatMap { it.events } + serverEvents

    private val serverEvents: List<Event<*>> by lazy {
        listOf(
            family(Api.WorkflowsChanged), family(Api.WorkflowRunChanged), family(Api.TeamChanged),
            family(Api.ScreensChanged, Capability.Management), family(Api.BrowserChanged, Capability.Management),
            family(Api.CapabilitiesChanged), family(Api.ExecutionCatalogChanged, Capability.Management),
            family(Api.ExecutionChanged), family(Api.SessionChanged), family(Api.Usage),
            family(Api.ProvidersChanged), family(Api.AgentsChanged), family(Api.RoutinesChanged), family(Api.RoutineRan),
            family(Api.KnowledgeChanged), family(Api.ArtifactChanged), family(Api.TaskChanged), family(Api.DevicesChanged),
            family(Api.ComputersChanged, Capability.Management),
        )
    }

    private fun <T> family(type: EventStream<T>, capability: Capability = Capability.Device) =
        Event(type.name, type.payload, setOf(capability), since = 9, deprecated = null)
}
