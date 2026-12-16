package kinuvo.server.rpc

import arrow.core.raise.Raise
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.View
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ViewUpdate
import kinuvo.server.ViewSource
import kinuvo.server.openViewStream
import kinuvo.server.openView
import kinuvo.server.toWireError
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.Unary
import kinuvo.server.Call
import kinuvo.server.Requirement
import kinuvo.server.Routes
import kinuvo.server.refusal
import kinuvo.server.respond

internal class Route(val requirement: Requirement, val ordered: Boolean, val open: (suspend (Call, JsonElement) -> Outcome<Flow<ViewUpdate>>)? = null,
    val handle: suspend (Call, JsonElement) -> Outcome<JsonElement>)

private class RouteTable(private val routes: Map<String, Route>) : Routes {
    override val methods get() = routes.keys

    override fun requirement(method: String) = routes[method]?.requirement

    override fun ordered(method: String) = routes[method]?.ordered == true

    override suspend fun dispatch(call: Call, operation: String, params: JsonElement): Outcome<JsonElement> {
        val route = routes[operation]
        refusal(call.caller.capabilities, operation, route?.requirement)?.let { return Outcome.Failed(it.toWireError()) }
        return requireNotNull(route).handle(call, params)
    }

    override suspend fun open(call: Call, operation: String, params: JsonElement): Outcome<Flow<ViewUpdate>> {
        val route = routes[operation]
        refusal(call.caller.capabilities, operation, route?.requirement)?.let { return Outcome.Failed(it.toWireError()) }
        val open = requireNotNull(route).open ?: return Outcome.Failed(WireError(WireErrorCode.InvalidParams, "$operation is not a view"))
        return open(call, params)
    }
}

/** Registers one handler per method; a method registered twice fails the build. Ordered routes run serially per Device. */
class RouteBuilder internal constructor() {
    private val routes = LinkedHashMap<String, Route>()

    private fun add(name: String, route: Route) = require(routes.put(name, route) == null) { "Duplicate route for $name" }

    /** Binds a catalog operation: the caller needs its declared capabilities, and [handler] may raise only its declared errors. */
    fun <P, R, E : OperationError> bind(operation: Unary<P, R, E>, ordered: Boolean = false, handler: suspend context(Raise<E>) Call.(P) -> R) =
        add(operation.name, Route(Requirement.of(operation.capabilities), ordered) { call, params -> respond(params, operation) { call.handler(it) } })

    /** Binds a view: the caller needs its declared capabilities to open it over an event stream; a request for it is refused. */
    fun <P, S, D, E : OperationError> bind(view: View<P, S, D, E>, handler: suspend context(Raise<E>) Call.(P) -> ViewSource<S, D>) =
        add(view.name, Route(Requirement.of(view.capabilities), ordered = false,
            handle = { _, _ -> Outcome.Failed(WireError(WireErrorCode.InvalidParams, "Open ${view.name} on the event stream")) },
            open = { call, params -> openView(view, params) { call.handler(it) } }))

    fun <P, S, D, E : OperationError> bindStream(view: View<P, S, D, E>, handler: suspend context(Raise<E>) Call.(P) -> Flow<ViewUpdate>) =
        add(view.name, Route(Requirement.of(view.capabilities), ordered = false,
            handle = { _, _ -> Outcome.Failed(WireError(WireErrorCode.InvalidParams, "Open ${view.name} on the event stream")) },
            open = { call, params -> openViewStream(view, params) { call.handler(it) } }))

    internal fun build(): Routes = RouteTable(routes.toMap())
}

fun routes(build: RouteBuilder.() -> Unit): Routes = RouteBuilder().apply(build).build()
