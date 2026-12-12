package kinuvo.protocol.operation

import kinuvo.protocol.artifact.ArtifactOperations
import kinuvo.protocol.knowledge.KnowledgeOperations
import kinuvo.protocol.team.TeamOperations
import kinuvo.protocol.workflow.WorkflowOperations

/** Every operation a Server binds, by family. A plugin's operations join the runtime catalog as descriptors. */
object Catalog {
    val families: List<OperationFamily<*>> = listOf(KnowledgeOperations, WorkflowOperations, TeamOperations, ArtifactOperations)
    val operations: List<Operation<*, *>> get() = families.flatMap { it.operations }
    val descriptors: List<OperationDescriptor> get() = operations.map { it.descriptor }
    val events: List<Event<*>> get() = families.flatMap { it.events }
}
