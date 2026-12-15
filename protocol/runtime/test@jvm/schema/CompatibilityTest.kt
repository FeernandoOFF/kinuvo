package kinuvo.protocol.schema

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.ErrorTypeDescriptor
import kinuvo.protocol.operation.EventDescriptor
import kinuvo.protocol.operation.Field
import kinuvo.protocol.operation.OperationDescriptor
import kinuvo.protocol.operation.OperationKind
import kinuvo.protocol.operation.PayloadDescriptor
import kinuvo.protocol.operation.Payloads
import kinuvo.protocol.operation.Retry
import kinuvo.protocol.operation.TypeDefinition
import kinuvo.protocol.operation.TypeDefinition.Enumeration
import kinuvo.protocol.operation.TypeDefinition.Union
import kinuvo.protocol.operation.TypeShape
import kinuvo.protocol.operation.TypeShape.Integer
import kinuvo.protocol.operation.TypeShape.Nullable
import kinuvo.protocol.operation.TypeShape.Ref
import kinuvo.protocol.operation.TypeShape.Text
import kinuvo.protocol.operation.Variant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ITEM = "Item"
private const val STATE = "State"
private const val SHAPE = "Shape"
private const val ERROR = "Error"

/** An [ITEM] whose only use of [STATE] is [field], so only that position decides whether a new enum value breaks. */
private fun stateAt(field: Field) = Fixture(item = listOf(Field("id", Text), field))

private fun Fixture.withState() = copy(states = states + "archived")

/** A small catalog: `items.get` takes an [ITEM] and returns one, and `items.changed` carries one. */
private data class Fixture(
    val item: List<Field> = listOf(Field("id", Text), Field("state", Ref(STATE)), Field("note", Text, optional = true), Field("shape", Ref(SHAPE))),
    val states: List<String> = listOf("open", "done"),
    val shapes: List<String> = listOf("dot"),
    val fallback: Boolean = false,
    val capabilities: Set<Capability> = setOf(Capability.Device),
    val codes: Set<String> = setOf("not_found"),
    val kind: OperationKind = OperationKind.Query,
    val extraOperation: Boolean = false,
    val event: Boolean = true,
    val error: List<Field>? = listOf(Field("code", Text), Field("message", Text), Field("data", TypeShape.Json, optional = true)),
    val version: Int = 9,
) {
    fun snapshot(): CatalogSnapshot {
        val payload = PayloadDescriptor(
            Ref(ITEM),
            mapOf(
                ITEM to TypeDefinition.Object(item),
                STATE to Enumeration(states),
                SHAPE to Union(shapes.map { Variant(it, Ref("shape.$it")) }, fallback),
            ) + shapes.associate { "shape.$it" to TypeDefinition.Object() },
        )
        fun operation(name: String) = OperationDescriptor(
            name, kind, capabilities, ErrorTypeDescriptor("items", codes), 9,
            Payloads.Unary(payload, payload), retry = Retry.Idempotent.takeIf { kind == OperationKind.Command },
        )
        return CatalogSnapshot(
            version,
            listOfNotNull(operation("items.get"), operation("items.list").takeIf { extraOperation }),
            listOfNotNull(EventDescriptor("items.changed", payload, setOf(Capability.Device), 9).takeIf { event }),
            envelopes = error?.let { mapOf("wireError" to PayloadDescriptor(Ref(ERROR), mapOf(ERROR to TypeDefinition.Object(it)))) }.orEmpty(),
        )
    }
}

private val released = Fixture()

private val allowed = mapOf(
    "nothing changes" to (released to released),
    "an operation is added" to (released to released.copy(extraOperation = true)),
    "an optional field is added" to (released to released.copy(item = released.item + Field("tags", TypeShape.ListOf(Text), optional = true))),
    "a nullable field is added" to (released to released.copy(item = released.item + Field("parent", Nullable(Text)))),
    "a required field becomes optional" to (released to released.copy(item = released.item.map { if (it.name == "id") it.copy(optional = true) else it })),
    "a variant is added to a union with a fallback" to (Fixture(fallback = true) to Fixture(fallback = true, shapes = listOf("dot", "square"))),
    "a union gains an unknown fallback" to (released to released.copy(fallback = true)),
    "a list starts dropping unknown values" to (stateAt(Field("states", TypeShape.ListOf(Ref(STATE)))) to stateAt(Field("states", TypeShape.ListOf(Ref(STATE), dropsUnknown = true)))),
    "a capability is dropped" to (released to released.copy(capabilities = emptySet())),
    "an error code is added" to (released to released.copy(codes = released.codes + "conflict")),
    "the error envelope gains an optional field" to (released to released.copy(error = released.error!! + Field("trace", Text, optional = true))),
    "an enum value is added at an optional field" to stateAt(Field("state", Ref(STATE), optional = true)).let { it to it.withState() },
    "an enum value is added at a nullable field" to stateAt(Field("state", Nullable(Ref(STATE)))).let { it to it.withState() },
    "an enum value is added in a KnownEnumSet" to stateAt(Field("states", TypeShape.ListOf(Ref(STATE), dropsUnknown = true))).let { it to it.withState() },
    "only the WebSocket protocol version changes" to (released to released.copy(version = 10)),
)

private val breaking = mapOf(
    "an operation is removed while the WebSocket protocol version changes" to (Fixture(extraOperation = true) to released.copy(version = 10)),
    "a union loses its unknown fallback" to (Fixture(fallback = true) to released),
    "a list stops dropping unknown values" to (stateAt(Field("states", TypeShape.ListOf(Ref(STATE), dropsUnknown = true))) to stateAt(Field("states", TypeShape.ListOf(Ref(STATE))))),
    "an operation is removed" to (Fixture(extraOperation = true) to released),
    "an event is removed" to (released to released.copy(event = false)),
    "a field is removed" to (released to released.copy(item = released.item.filter { it.name != "note" })),
    "a field is renamed" to (released to released.copy(item = released.item.map { if (it.name == "note") it.copy(name = "comment") else it })),
    "a field changes type" to (released to released.copy(item = released.item.map { if (it.name == "id") it.copy(shape = Integer) else it })),
    "a field becomes nullable" to (released to released.copy(item = released.item.map { if (it.name == "id") it.copy(shape = Nullable(Text)) else it })),
    "a required field is added" to (released to released.copy(item = released.item + Field("owner", Text))),
    "an optional field becomes required" to (released to released.copy(item = released.item.map { if (it.name == "note") it.copy(optional = false) else it })),
    "an enum value is removed" to (released to released.copy(states = listOf("open"))),
    "an enum value is added where unknowns aren't tolerated" to (released to released.copy(states = released.states + "archived")),
    "a variant is removed" to (Fixture(shapes = listOf("dot", "square")) to released),
    "a variant is added to a union without a fallback" to (released to released.copy(shapes = released.shapes + "square")),
    "the kind changes" to (released to released.copy(kind = OperationKind.Command)),
    "a capability is required" to (released to released.copy(capabilities = setOf(Capability.Device, Capability.Management))),
    "an error code is removed" to (released to released.copy(codes = emptySet())),
    "the error envelope loses a field" to (released to released.copy(error = released.error!!.filter { it.name != "message" })),
    "the error envelope renames a field" to (released to released.copy(error = released.error!!.map { if (it.name == "message") it.copy(name = "text") else it })),
    "the error code changes type" to (released to released.copy(error = released.error!!.map { if (it.name == "code") it.copy(shape = Integer) else it })),
    "an envelope is removed" to (released to released.copy(error = null)),
    "an enum value is added in a list of nullable values" to stateAt(Field("states", TypeShape.ListOf(Nullable(Ref(STATE))), optional = true)).let { it to it.withState() },
    "an enum value is added in a nullable list" to stateAt(Field("states", Nullable(TypeShape.ListOf(Ref(STATE))))).let { it to it.withState() },
    "an enum value is added in a map of nullable values" to stateAt(Field("states", TypeShape.MapOf(Text, Nullable(Ref(STATE))), optional = true)).let { it to it.withState() },
)

val CompatibilityTest by testSuite {
    allowed.forEach { (change, pair) ->
        test("allowed: $change") {
            val (before, after) = pair
            assertEquals(emptyList(), Compatibility.breaks(before.snapshot(), after.snapshot()))
        }
    }

    breaking.forEach { (change, pair) ->
        test("breaking: $change") {
            val (before, after) = pair
            assertTrue(Compatibility.breaks(before.snapshot(), after.snapshot()).isNotEmpty(), "$change was not reported")
        }
    }

    test("an enum value may be added where the field is optional or nullable") {
        val tolerant = released.copy(item = listOf(Field("state", Ref(STATE), optional = true), Field("previous", Nullable(Ref(STATE)))))
        assertEquals(emptyList(), Compatibility.breaks(tolerant.snapshot(), tolerant.copy(states = tolerant.states + "archived").snapshot()))
    }

    test("an enum value used anywhere intolerant breaks, even if another use tolerates it") {
        val mixed = released.copy(item = listOf(Field("state", Ref(STATE), optional = true), Field("history", TypeShape.ListOf(Ref(STATE)))))
        assertEquals(
            listOf(Break("items.get.params.history[]", "enum value 'archived' added where unknowns aren't tolerated")),
            Compatibility.breaks(mixed.snapshot(), mixed.copy(states = mixed.states + "archived").snapshot()).filter { it.path.startsWith("items.get.params") },
        )
    }

    test("a break names the path and the change") {
        assertEquals(
            listOf(
                Break("items.get.params.note", "field removed"),
                Break("items.get.result.note", "field removed"),
                Break("event items.changed.payload.note", "field removed"),
            ),
            Compatibility.breaks(released.snapshot(), released.copy(item = released.item.filter { it.name != "note" }).snapshot()),
        )
    }

    test("types compare by shape, so renaming a Kotlin type without changing the wire is allowed") {
        val renamed = released.snapshot().let { snapshot ->
            fun PayloadDescriptor.renamed() = PayloadDescriptor(
                Ref("Renamed"),
                definitions.mapKeys { if (it.key == ITEM) "Renamed" else it.key },
            )
            snapshot.copy(
                operations = snapshot.operations.map { it.copy(payloads = (it.payloads as Payloads.Unary).let { p -> Payloads.Unary(p.params.renamed(), p.result.renamed()) }) },
                events = snapshot.events.map { it.copy(payload = it.payload.renamed()) },
            )
        }
        assertEquals(emptyList(), Compatibility.breaks(released.snapshot(), renamed))
    }
}
