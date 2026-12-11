package kinuvo.server.rpc

import arrow.core.raise.Raise
import kinuvo.protocol.Frame
import kinuvo.protocol.Method
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.Unary
import kinuvo.server.Call
import kinuvo.server.Requirement
import kinuvo.server.Routes
import kinuvo.server.capabilities
import kinuvo.server.ServerError
import kinuvo.server.failure
import kinuvo.server.refusal
import kinuvo.server.respond

internal class Route(val requirement: Requirement, val ordered: Boolean, val handle: suspend (Call, Frame.Request) -> Frame.Response)

private class RouteTable(private val routes: Map<String, Route>) : Routes {
    override val methods get() = routes.keys

    override fun requirement(method: String) = routes[method]?.requirement

    override fun ordered(method: String) = routes[method]?.ordered == true

    override suspend fun dispatch(call: Call, request: Frame.Request): Frame.Response {
        val route = routes[request.method]
        refusal(call.caller.capabilities, request.method, route?.requirement)?.let { return request.failure(it) }
        return requireNotNull(route).handle(call, request)
    }
}

/** Registers one handler per method; a method registered twice fails the build. An `ordered` route runs on the connection's loop in arrival order; the rest run concurrently. */
class RouteBuilder internal constructor() {
    private val routes = LinkedHashMap<String, Route>()

    private fun add(name: String, route: Route) = require(routes.put(name, route) == null) { "Duplicate route for $name" }

    /** Binds a catalog operation: the caller needs its declared capabilities, and [handler] may raise only its declared errors. */
    fun <P, R, E : OperationError> bind(operation: Unary<P, R, E>, ordered: Boolean = false, handler: suspend context(Raise<E>) Call.(P) -> R) =
        add(operation.name, Route(Requirement.all(operation.capabilities), ordered) { call, request -> respond<P, R, E>(request, operation, { call.handler(it) }) })

    fun <P, R> route(method: Method<P, R>, requirement: Requirement, ordered: Boolean = false, handler: suspend context(Raise<ServerError>) Call.(P) -> R) =
        add(method.name, Route(requirement, ordered) { call, request -> respond(request, method) { call.handler(it) } })

    /** A route that needs management access. */
    fun <P, R> handle(method: Method<P, R>, ordered: Boolean = false, handler: suspend context(Raise<ServerError>) Call.(P) -> R) = route(method, Requirement.all(setOf(Capability.Management)), ordered, handler)

    /** A route any paired Device may call. */
    fun <P, R> device(method: Method<P, R>, ordered: Boolean = false, handler: suspend context(Raise<ServerError>) Call.(P) -> R) = route(method, Requirement.all(setOf(Capability.Device)), ordered, handler)

    /** A route only another Server's execution link may call. */
    fun <P, R> linked(method: Method<P, R>, ordered: Boolean = false, handler: suspend context(Raise<ServerError>) Call.(P) -> R) = route(method, Requirement.all(setOf(Capability.Link)), ordered, handler)

    /** A route a paired Device or an execution link may call. */
    fun <P, R> deviceOrLinked(method: Method<P, R>, ordered: Boolean = false, handler: suspend context(Raise<ServerError>) Call.(P) -> R) = route(method, Requirement.DeviceOrLink, ordered, handler)

    internal fun build(): Routes = RouteTable(routes.toMap())
}

fun routes(build: RouteBuilder.() -> Unit): Routes = RouteBuilder().apply(build).build()
