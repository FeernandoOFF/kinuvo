package kinuvo.protocol.operation

import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName
import kotlin.reflect.KClass
import kinuvo.protocol.EventStream
import kinuvo.protocol.RequestType
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** How an operation is called: one result ([Query], [Command]), a snapshot then deltas ([View]), events ([Run]), or a call the Server makes to a Device ([DeviceCall]). */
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
    /** No automatic resend after an uncertain outcome. */
    Never,
}

/** An expected failure of an operation: a [kinuvo.protocol.WireErrorCode] clients branch on, a [message] for people and optional [data]. */
interface OperationError {
    val code: String
    val message: String
    val data: JsonElement? get() = null
}

/** A family's sealed error type [type], as its companion: the [name] and the codes its cases carry. */
open class ErrorType<E : OperationError>(private val type: KClass<E>, val name: String, vararg codes: String) {
    val descriptor = ErrorTypeDescriptor(name, codes.toSet())

    /** Whether [error] is one of this type's cases, e.g. one that crossed a contract that can only throw. */
    fun declares(error: OperationError) = type.isInstance(error)
}

@Serializable
data class ErrorTypeDescriptor(val name: String, val codes: Set<String>)

@Serializable
data class Deprecation(val since: Int, val reason: String)

/** An operation's payload types, by kind. */
@Serializable
sealed interface Payloads {
    @Serializable @SerialName("unary") data class Unary(val params: PayloadDescriptor, val result: PayloadDescriptor) : Payloads
    @Serializable @SerialName("view") data class View(val params: PayloadDescriptor, val snapshot: PayloadDescriptor, val delta: PayloadDescriptor) : Payloads
    @Serializable @SerialName("run") data class Run(val input: PayloadDescriptor, val event: PayloadDescriptor) : Payloads
    @Serializable @SerialName("deviceCall") data class DeviceCall(val request: PayloadDescriptor, val reply: PayloadDescriptor) : Payloads
}

/** An operation as data, for gateways, schemas and plugin operations that have no Kotlin serializers. */
@Serializable
data class OperationDescriptor(
    val name: String,
    val kind: OperationKind,
    val capabilities: Set<Capability>,
    val errors: ErrorTypeDescriptor,
    val since: Int,
    val payloads: Payloads,
    val deprecated: Deprecation? = null,
    val retry: Retry? = null,
    val sensitive: Boolean = false,
) {
    init {
        val expected = when (kind) {
            OperationKind.Query, OperationKind.Command -> Payloads.Unary::class
            OperationKind.View -> Payloads.View::class
            OperationKind.Run -> Payloads.Run::class
            OperationKind.DeviceCall -> Payloads.DeviceCall::class
        }
        require(expected.isInstance(payloads)) { "$name: a $kind has ${expected.simpleName} payloads" }
        require((kind == OperationKind.Command) == (retry != null)) { "$name: only commands declare retry semantics" }
    }
}

/** A Server-sent event as data. */
@Serializable
data class EventDescriptor(val name: String, val payload: PayloadDescriptor, val capabilities: Set<Capability>, val since: Int, val deprecated: Deprecation? = null)

/** An operation of the catalog with params [P], declaring failures [E]. */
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
    /** Its params hold a credential, so a payload that doesn't decode is reported without echoing it. */
    val sensitive: Boolean = false,
) : Operation<P, E>, RequestType<P, R> {
    override val descriptor by lazy {
        OperationDescriptor(name, kind, capabilities, errors.descriptor, since, Payloads.Unary(params.descriptor.toPayload(), result.descriptor.toPayload()), deprecated, retry, sensitive)
    }

    override fun toString() = name
}

/** A view: a [S] snapshot, then [D] deltas. Renamed for Swift, where `View` is SwiftUI's. */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "OperationView")
class View<P, S, D, E : OperationError> internal constructor(
    override val name: String,
    override val params: KSerializer<P>,
    val snapshot: KSerializer<S>,
    val delta: KSerializer<D>,
    override val errors: ErrorType<E>,
    override val capabilities: Set<Capability>,
    override val since: Int,
    override val deprecated: Deprecation?,
) : Operation<P, E> {
    override val kind get() = OperationKind.View
    override val descriptor by lazy {
        OperationDescriptor(name, kind, capabilities, errors.descriptor, since, Payloads.View(params.descriptor.toPayload(), snapshot.descriptor.toPayload(), delta.descriptor.toPayload()), deprecated)
    }

    override fun toString() = name
}

/** A run: [P] input, then a stream of [V] events. */
class Run<P, V, E : OperationError> internal constructor(
    override val name: String,
    override val params: KSerializer<P>,
    val event: KSerializer<V>,
    override val errors: ErrorType<E>,
    override val capabilities: Set<Capability>,
    override val since: Int,
    override val deprecated: Deprecation?,
) : Operation<P, E> {
    override val kind get() = OperationKind.Run
    override val descriptor by lazy {
        OperationDescriptor(name, kind, capabilities, errors.descriptor, since, Payloads.Run(params.descriptor.toPayload(), event.descriptor.toPayload()), deprecated)
    }

    override fun toString() = name
}

/** A call the Server makes to a Device holding [capabilities]: a [P] request answered by an [R] reply. */
class DeviceCall<P, R, E : OperationError> internal constructor(
    override val name: String,
    override val params: KSerializer<P>,
    val reply: KSerializer<R>,
    override val errors: ErrorType<E>,
    override val capabilities: Set<Capability>,
    override val since: Int,
    override val deprecated: Deprecation?,
) : Operation<P, E> {
    override val kind get() = OperationKind.DeviceCall
    override val descriptor by lazy {
        OperationDescriptor(name, kind, capabilities, errors.descriptor, since, Payloads.DeviceCall(params.descriptor.toPayload(), reply.descriptor.toPayload()), deprecated)
    }

    override fun toString() = name
}

/** An event the Server sends to callers holding [capabilities]. */
class Event<T> internal constructor(override val name: String, override val payload: KSerializer<T>, val capabilities: Set<Capability>, val since: Int, val deprecated: Deprecation?) : EventStream<T> {
    val descriptor by lazy { EventDescriptor(name, payload.descriptor.toPayload(), capabilities, since, deprecated) }

    override fun toString() = name
}

/** One feature's operations and events. Declare each as a property, so the family lists them in declaration order. */
abstract class OperationFamily<E : OperationError>(private val errors: ErrorType<E>, private val since: Int) {
    private val declared = mutableListOf<Operation<*, E>>()
    private val declaredEvents = mutableListOf<Event<*>>()
    val operations: List<Operation<*, E>> get() = declared
    val events: List<Event<*>> get() = declaredEvents

    protected fun <P, R> query(name: String, params: KSerializer<P>, result: KSerializer<R>, vararg requires: Capability, since: Int = this.since, deprecated: Deprecation? = null, sensitive: Boolean = false) =
        add(Unary(name, OperationKind.Query, params, result, errors, requires.toSet(), since, deprecated, retry = null, sensitive = sensitive))

    protected fun <P, R> command(name: String, params: KSerializer<P>, result: KSerializer<R>, retry: Retry, vararg requires: Capability, since: Int = this.since, deprecated: Deprecation? = null, sensitive: Boolean = false) =
        add(Unary(name, OperationKind.Command, params, result, errors, requires.toSet(), since, deprecated, retry, sensitive))

    protected fun <P, S, D> view(name: String, params: KSerializer<P>, snapshot: KSerializer<S>, delta: KSerializer<D>, vararg requires: Capability, since: Int = this.since, deprecated: Deprecation? = null) =
        add(View(name, params, snapshot, delta, errors, requires.toSet(), since, deprecated))

    protected fun <P, V> run(name: String, input: KSerializer<P>, event: KSerializer<V>, vararg requires: Capability, since: Int = this.since, deprecated: Deprecation? = null) =
        add(Run(name, input, event, errors, requires.toSet(), since, deprecated))

    protected fun <P, R> deviceCall(name: String, request: KSerializer<P>, reply: KSerializer<R>, vararg requires: Capability, since: Int = this.since, deprecated: Deprecation? = null) =
        add(DeviceCall(name, request, reply, errors, requires.toSet(), since, deprecated))

    protected fun <T> event(name: String, payload: KSerializer<T>, vararg requires: Capability, since: Int = this.since, deprecated: Deprecation? = null) =
        Event(name, payload, requires.toSet(), since, deprecated).also { declaredEvents += it }

    private fun <O : Operation<*, E>> add(operation: O) = operation.also { declared += it }
}
