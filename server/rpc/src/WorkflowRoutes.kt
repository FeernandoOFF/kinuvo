package kinuvo.server.rpc

import kinuvo.protocol.workflow.WorkflowOperations

internal fun RouteBuilder.workflowRoutes() = with(WorkflowOperations) {
    bind(List) { server.workflows.list() }
    bind(Get) { server.workflows.get(it) }
    bind(Create) { server.workflows.save(it, create = true) }
    bind(Update) { server.workflows.save(it, create = false) }
    bind(Delete) { server.workflows.delete(it) }
    bind(Run) { server.workflows.run(it.id, it.input) }
    bind(RetryRun) { server.workflows.retry(it) }
    bind(Cancel) { server.workflows.cancel(it) }
    bind(Runs) { server.workflows.history(it) }
}
