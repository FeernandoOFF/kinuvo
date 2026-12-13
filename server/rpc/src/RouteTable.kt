package kinuvo.server.rpc

import arrow.core.raise.Raise
import kinuvo.protocol.Frame
import kinuvo.protocol.Method
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.View
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ViewUpdate
import kinuvo.server.ViewSource
import kinuvo.server.openView
import kinuvo.server.toWireError
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.Unary
import kinuvo.server.Call
import kinuvo.server.Requirement
import kinuvo.server.Routes
import kinuvo.server.ServerError
import kinuvo.server.failure
import kinuvo.server.refusal
import kinuvo.server.respond

internal class Route(val requirement: Requirement, val ordered: Boolean, val open: (suspend (Call, JsonElement) -> Outcome<Flow<ViewUpdate>>)? = null,
    val handle: suspend (Call, Frame.Request) -> Frame.Response)

private class RouteTable(private val routes: Map<String, Route>) : Routes {
    override val methods get() = routes.keys

    override fun requirement(method: String) = routes[method]?.requirement

    override fun ordered(method: String) = routes[method]?.ordered == true

    override suspend fun dispatch(call: Call, request: Frame.Request): Frame.Response {
        val route = routes[request.method]
        refusal(call.caller.capabilities, request.method, route?.requirement)?.let { return request.failure(it) }
        return requireNotNull(route).handle(call, request)
    }

    override suspend fun open(call: Call, operation: String, params: JsonElement): Outcome<Flow<ViewUpdate>> {
        val route = routes[operation]
        refusal(call.caller.capabilities, operation, route?.requirement)?.let { return Outcome.Failed(it.toWireError()) }
        val open = requireNotNull(route).open ?: return Outcome.Failed(WireError(WireErrorCode.InvalidParams, "$operation is not a view"))
        return open(call, params)
    }
}

/** Registers one handler per method; a method registered twice fails the build. An `ordered` route runs on the connection's loop in arrival order; the rest run concurrently. */
class RouteBuilder internal constructor() {
    private val routes = LinkedHashMap<String, Route>()

    private fun add(name: String, route: Route) = require(routes.put(name, route) == null) { "Duplicate route for $name" }

    /** Binds a catalog operation: the caller needs its declared capabilities, and [handler] may raise only its declared errors. */
    fun <P, R, E : OperationError> bind(operation: Unary<P, R, E>, ordered: Boolean = false, handler: suspend context(Raise<E>) Call.(P) -> R) =
        add(operation.name, Route(Requirement.of(operation.capabilities), ordered) { call, request -> respond(request, operation) { call.handler(it) } })

    /** Binds a view: the caller needs its declared capabilities to open it over an event stream; a request for it is refused. */
    fun <P, S, D, E : OperationError> bind(view: View<P, S, D, E>, handler: suspend context(Raise<E>) Call.(P) -> ViewSource<S, D>) =
        add(view.name, Route(Requirement.of(view.capabilities), ordered = false,
            handle = { _, request -> Frame.Response(request.id, ok = false, error = WireError(WireErrorCode.InvalidParams, "Open ${view.name} on the event stream")) },
            open = { call, params -> openView(view, params) { call.handler(it) } }))

    fun <P, R> route(method: Method<P, R>, requirement: Requirement, ordered: Boolean = false, handler: suspend context(Raise<ServerError>) Call.(P) -> R) =
        add(method.name, Route(requirement, ordered) { call, request -> respond(request, method) { call.handler(it) } })

    /** A route that needs management access. */
    fun <P, R> handle(method: Method<P, R>, ordered: Boolean = false, handler: suspend context(Raise<ServerError>) Call.(P) -> R) = route(method, Requirement.all(setOf(Capability.Management)), ordered, handler)

    /** A route any paired Device may call. */
    fun <P, R> device(method: Method<P, R>, ordered: Boolean = false, handler: suspend context(Raise<ServerError>) Call.(P) -> R) = route(method, Requirement.all(setOf(Capability.Device)), ordered, handler)

    /** A route a paired Device or an execution link may call. */
    fun <P, R> deviceOrLinked(method: Method<P, R>, ordered: Boolean = false, handler: suspend context(Raise<ServerError>) Call.(P) -> R) = route(method, Requirement.DeviceOrLink, ordered, handler)

    internal fun build(): Routes = RouteTable(routes.toMap())
}

fun routes(build: RouteBuilder.() -> Unit): Routes = RouteBuilder().apply(build).build()
