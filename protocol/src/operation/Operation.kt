package kinuvo.protocol.operation

import kinuvo.protocol.RequestType
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** How an operation is called: one result ([Query], [Command]), a snapshot then deltas ([View]), AG-UI events ([Run]), or a call the Server makes to a Device ([DeviceCall]). */
@Serializable
enum class OperationKind { Query, Command, View, Run, DeviceCall }

/** What a caller's credential grants. An operation needs every capability it declares; one that declares none is open to any authenticated caller. */
@Serializable
enum class Capability {
    /** A paired Device. */
    Device,
    /** Managing the Server: settings, Agents, Devices. */
    Management,
    /** Another Server's execution link. */
    Link,
}

/** Whether a command may be resent after an uncertain outcome. */
@Serializable
enum class Retry {
    /** Sending it again leaves the same state. */
    Idempotent,
    /** The Server drops a resend with the same submission id. */
    Deduplicated,
    /** The caller's idempotency key returns the first result. */
    Keyed,
}

/** An expected failure of an operation: a [kinuvo.protocol.WireErrorCode] clients branch on, a [message] for people and optional [data]. */
interface OperationError {
    val code: String
    val message: String
    val data: JsonElement? get() = null
}

/** A family's sealed error type, as its companion: the [name] and the codes its cases carry. */
open class ErrorType<E : OperationError>(val name: String, vararg codes: String) {
    val descriptor = ErrorTypeDescriptor(name, codes.toSet())
}

@Serializable
data class ErrorTypeDescriptor(val name: String, val codes: Set<String>)

@Serializable
data class Deprecation(val since: Int, val reason: String)

/** An operation as data, for gateways, schemas and plugin operations that have no Kotlin serializers. */
@Serializable
data class OperationDescriptor(
    val name: String,
    val kind: OperationKind,
    val capabilities: Set<Capability>,
    val errors: ErrorTypeDescriptor,
    val since: Int,
    val deprecated: Deprecation? = null,
    val retry: Retry? = null,
)

/** An operation of the catalog with params [P], declaring failures [E]. Views, runs and Device calls add their own kinds. */
sealed interface Operation<P, E : OperationError> {
    val name: String
    val kind: OperationKind
    val params: KSerializer<P>
    val errors: ErrorType<E>
    val capabilities: Set<Capability>
    val since: Int
    val deprecated: Deprecation?
    val descriptor: OperationDescriptor
}

/** A query or command: params in, one result [R] or an [E] out. */
class Unary<P, R, E : OperationError> internal constructor(
    override val name: String,
    override val kind: OperationKind,
    override val params: KSerializer<P>,
    override val result: KSerializer<R>,
    override val errors: ErrorType<E>,
    override val capabilities: Set<Capability>,
    override val since: Int,
    override val deprecated: Deprecation?,
    val retry: Retry?,
) : Operation<P, E>, RequestType<P, R> {
    override val descriptor get() = OperationDescriptor(name, kind, capabilities, errors.descriptor, since, deprecated, retry)

    override fun toString() = name
}

/** One feature's operations. Declare each as a property, so the family lists them in declaration order. */
abstract class OperationFamily<E : OperationError>(private val errors: ErrorType<E>, private val since: Int) {
    private val declared = mutableListOf<Operation<*, E>>()
    val operations: List<Operation<*, E>> get() = declared

    protected fun <P, R> query(name: String, params: KSerializer<P>, result: KSerializer<R>, vararg requires: Capability, since: Int = this.since, deprecated: Deprecation? = null) =
        add(Unary(name, OperationKind.Query, params, result, errors, requires.toSet(), since, deprecated, retry = null))

    protected fun <P, R> command(name: String, params: KSerializer<P>, result: KSerializer<R>, retry: Retry, vararg requires: Capability, since: Int = this.since, deprecated: Deprecation? = null) =
        add(Unary(name, OperationKind.Command, params, result, errors, requires.toSet(), since, deprecated, retry))

    private fun <O : Operation<*, E>> add(operation: O) = operation.also { declared += it }
}
