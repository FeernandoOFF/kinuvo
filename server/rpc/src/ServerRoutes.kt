package kinuvo.server.rpc

import kinuvo.server.Routes

/** Every route of a Server, grouped by feature. */
fun serverRoutes(): Routes = routes {
    sessionRoutes()
    teamRoutes()
    agentRoutes()
    skillRoutes()
    executionRoutes()
    screenRoutes()
    browserRoutes()
    computerRoutes()
    voiceRoutes()
    knowledgeRoutes()
    boardRoutes()
    routineRoutes()
    workflowRoutes()
    secretRoutes()
    mcpRoutes()
    settingsRoutes()
    pluginRoutes()
    providerRoutes()
    deviceRoutes()
    pushRoutes()
    artifactRoutes()
    surfaceRoutes()
}
