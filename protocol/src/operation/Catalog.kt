package kinuvo.protocol.operation

import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.artifact.ArtifactOperations
import kinuvo.protocol.board.TaskOperations
import kinuvo.protocol.browser.BrowserOperations
import kinuvo.protocol.computer.ComputerOperations
import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.knowledge.KnowledgeOperations
import kinuvo.protocol.mcp.McpOperations
import kinuvo.protocol.plugin.PluginOperations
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
    val families: List<OperationFamily<*>> = listOf(KnowledgeOperations, WorkflowOperations, TaskOperations, RoutineOperations, TeamOperations, ArtifactOperations, ScreenOperations, SecretOperations, VoiceOperations, SkillOperations, McpOperations, ProviderOperations, AgentOperations, ComputerOperations, BrowserOperations, DeviceOperations, ServiceOperations, PluginOperations, AttachmentOperations, SurfaceOperations, ExecutionOperations, SessionOperations, ChatOperations)
    val operations: List<Operation<*, *>> get() = families.flatMap { it.operations }
    val descriptors: List<OperationDescriptor> get() = operations.map { it.descriptor }
    val events: List<Event<*>> get() = families.flatMap { it.events }
}
