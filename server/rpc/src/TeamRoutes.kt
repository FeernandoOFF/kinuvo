package kinuvo.server.rpc

import kinuvo.protocol.team.TeamOperations

internal fun RouteBuilder.teamRoutes() = with(TeamOperations) {
    bind(List) { server.teams.list() }
    bind(Get) { server.teams.get(it) }
    bind(Create) { server.teams.create(it) }
    bind(Update) { server.teams.update(it) }
    bind(Delete) { server.teams.delete(it) }
    bind(Send) { server.teams.send(it) }
    bind(Stop) { server.teams.stop(it) }
    bind(Respond) { server.teams.respond(it, caller.deviceId, caller.management) }
}
