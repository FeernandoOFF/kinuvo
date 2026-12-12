package kinuvo.server.rpc

import kinuvo.protocol.Api
import kinuvo.protocol.agent.AgentOperations

internal fun RouteBuilder.agentRoutes() {
    with(AgentOperations) {
        bind(List) { server.execution.agents() }
        bind(Get) { server.execution.agentDetails(it.agentId) }
        bind(Create) { server.execution.createAgent(it) }
        bind(Update) { server.execution.updateAgent(it).also { server.capabilitiesChanged() } }
        bind(Delete) { server.admin.delete(it.agentId.value) }
        bind(TestExec) { server.admin.testExec(it) }
        bind(ServerRules) { server.admin.serverRules() }
        bind(SaveServerRules) { server.admin.saveServerRules(it).also { server.capabilitiesChanged() } }
    }
    handle(Api.ImageModel) { server.admin.imageModel() }
    handle(Api.SaveImageModel) { server.admin.saveImageModel(it).also { server.capabilitiesChanged() } }
}
