package kinuvo.server

import kinuvo.protocol.Frame
import kinuvo.protocol.operation.Capability

/** One request being answered: the Server's services and the connection it arrived on. */
class Call(val server: ServerServices, val caller: Caller, val requestId: String)

/** Answers requests by method, checking the caller's capabilities first. `server/rpc` implements it; [ServerRuntime] keeps the connection, authentication and frames. */
interface Routes {
    /** Every method with a route. */
    val methods: Set<String>

    /** What a caller needs for [method], or null when it has no route. */
    fun capabilities(method: String): Set<Capability>?

    /** Whether the method must finish, in arrival order, before the connection reads the next request. */
    fun ordered(method: String): Boolean

    suspend fun dispatch(call: Call, request: Frame.Request): Frame.Response
}

/** What this connection's credential grants: an execution link only [Capability.Link], a Device [Capability.Device] and, with management access, [Capability.Management]. */
val Caller.capabilities: Set<Capability>
    get() = when {
        linked -> setOf(Capability.Link)
        management -> setOf(Capability.Device, Capability.Management)
        else -> setOf(Capability.Device)
    }

/**
 * Why a caller holding [granted] may not call [method], which needs [required] (null when it has no route), or null when it
 * may. A link hears only that it is restricted, and a Device without management access doesn't learn which methods exist.
 */
fun refusal(granted: Set<Capability>, method: String, required: Set<Capability>?): AccessError? = when {
    required != null && granted.containsAll(required) -> null
    Capability.Link in granted -> AccessError.LinkRestricted
    Capability.Management !in granted && (required == null || Capability.Management in required) -> AccessError.ManagementRequired
    else -> AccessError.UnknownMethod(method)
}
