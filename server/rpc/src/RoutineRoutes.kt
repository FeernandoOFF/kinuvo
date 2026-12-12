package kinuvo.server.rpc

import kinuvo.protocol.routine.RoutineOperations

internal fun RouteBuilder.routineRoutes() = with(RoutineOperations) {
    bind(List) { server.routines.list(it.agentId) }
    bind(Create) { server.routines.create(it) }
    bind(Update) { server.routines.update(it) }
    bind(Run) { server.routines.run(it) }
    bind(Remove) { server.routines.remove(it) }
}
