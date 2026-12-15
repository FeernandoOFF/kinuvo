package kinuvo.protocol.schema

import kinuvo.protocol.operation.EventDescriptor
import kinuvo.protocol.operation.OperationDescriptor
import kinuvo.protocol.operation.PayloadDescriptor
import kinuvo.protocol.operation.Payloads
import kinuvo.protocol.operation.TypeDefinition
import kinuvo.protocol.operation.TypeShape
import kinuvo.protocol.operation.required

/** A change an older peer of the same protocol version can't decode or call: where, and what changed. */
data class Break(val path: String, val reason: String) {
    override fun toString() = "$path: $reason"
}

/**
 * Compares a catalog with the last release's (ADR 0051): operations, events and the envelopes around them. Within one HTTP catalog major
 * version a change may only add operations and events, optional or nullable fields, enum values where every use tolerates
 * unknowns (an optional or nullable field, or a [KnownEnumSet][kinuvo.protocol.KnownEnumSet]), and union variants where the
 * union has an unknown fallback. Types are compared by shape, not serial name, since only
 * discriminator tags are on the wire. A different HTTP catalog major version resets the baseline.
 */
object Compatibility {
    fun breaks(released: CatalogSnapshot, current: CatalogSnapshot): List<Break> {
        if (released.catalogMajor != current.catalogMajor) return emptyList()
        val breaks = mutableListOf<Break>()
        val comparison = Comparison(released, current)
        val operations = current.operations.associateBy { it.name }
        released.operations.forEach { old ->
            val new = operations[old.name] ?: return@forEach run { breaks += Break(old.name, "operation removed") }
            breaks += comparison.operation(old, new)
        }
        val events = current.events.associateBy { it.name }
        released.events.forEach { old ->
            val new = events[old.name] ?: return@forEach run { breaks += Break("event ${old.name}", "event removed") }
            breaks += comparison.event(old, new)
        }
        released.envelopes.forEach { (name, old) ->
            val new = current.envelopes[name] ?: return@forEach run { breaks += Break("envelope $name", "envelope removed") }
            breaks += Payload(old.within(released), new.within(current)).compare("envelope $name")
        }
        return breaks
    }

    private fun PayloadDescriptor.within(catalog: CatalogSnapshot) = if (catalog.definitions.isEmpty()) this else copy(definitions = catalog.definitions + definitions)

    private fun Comparison.operation(old: OperationDescriptor, new: OperationDescriptor): List<Break> = buildList {
        val at = old.name
        if (old.kind != new.kind) return listOf(Break(at, "kind changed from ${old.kind} to ${new.kind}"))
        (new.capabilities - old.capabilities).forEach { add(Break(at, "now requires $it")) }
        if (old.since != new.since) add(Break(at, "since changed from ${old.since} to ${new.since}"))
        if (old.retry != new.retry) add(Break(at, "retry changed from ${old.retry} to ${new.retry}"))
        (old.errors.codes - new.errors.codes).forEach { add(Break(at, "error code $it removed")) }
        slots(old.payloads).zip(slots(new.payloads)).forEach { (o, n) -> addAll(Payload(o.second.within(released), n.second.within(current)).compare("$at.${o.first}")) }
    }

    private fun Comparison.event(old: EventDescriptor, new: EventDescriptor): List<Break> = buildList {
        val at = "event ${old.name}"
        (new.capabilities - old.capabilities).forEach { add(Break(at, "now requires $it")) }
        if (old.since != new.since) add(Break(at, "since changed from ${old.since} to ${new.since}"))
        addAll(Payload(old.payload.within(released), new.payload.within(current)).compare("$at.payload"))
    }

    private class Comparison(val released: CatalogSnapshot, val current: CatalogSnapshot)

    private fun slots(payloads: Payloads) = when (payloads) {
        is Payloads.Unary -> listOf("params" to payloads.params, "result" to payloads.result)
        is Payloads.View -> listOf("params" to payloads.params, "snapshot" to payloads.snapshot, "delta" to payloads.delta)
        is Payloads.Run -> listOf("params" to payloads.input, "event" to payloads.event)
        is Payloads.DeviceCall -> listOf("request" to payloads.request, "reply" to payloads.reply)
    }

    private class Payload(val old: PayloadDescriptor, val new: PayloadDescriptor) {
        val breaks = mutableListOf<Break>()
        /** Definition pairs already compared, and whether at a field that tolerates unknown enum values. */
        val seen = mutableSetOf<Triple<String, String, Boolean>>()

        fun compare(path: String): List<Break> {
            shape(old.root, new.root, path, tolerant = false)
            return breaks
        }

        fun shape(old: TypeShape, new: TypeShape, path: String, tolerant: Boolean) {
            when {
                old is TypeShape.Nullable && new is TypeShape.Nullable -> shape(old.of, new.of, path, tolerant)
                old is TypeShape.ListOf && new is TypeShape.ListOf -> {
                    if (old.dropsUnknown && !new.dropsUnknown) breaks += Break(path, "list no longer drops unknown values")
                    shape(old.element, new.element, "$path[]", tolerant = old.dropsUnknown)
                }
                old is TypeShape.MapOf && new is TypeShape.MapOf -> {
                    shape(old.key, new.key, "$path{key}", tolerant = false)
                    shape(old.value, new.value, "$path{}", tolerant = false)
                }
                old is TypeShape.Ref && new is TypeShape.Ref -> definition(old.name, new.name, path, tolerant)
                old != new -> breaks += Break(path, "type changed from ${old.label()} to ${new.label()}")
            }
        }

        fun definition(oldKey: String, newKey: String, path: String, tolerant: Boolean) {
            if (!seen.add(Triple(oldKey, newKey, tolerant))) return
            val old = this.old.definitions[oldKey]
            val new = this.new.definitions[newKey]
            when {
                old == null || new == null -> if (old != new) breaks += Break(path, "definition missing")
                old is TypeDefinition.Object && new is TypeDefinition.Object -> fields(old, new, path)
                old is TypeDefinition.Enumeration && new is TypeDefinition.Enumeration -> {
                    (old.values - new.values.toSet()).forEach { breaks += Break(path, "enum value '$it' removed") }
                    if (!tolerant) (new.values - old.values.toSet()).forEach { breaks += Break(path, "enum value '$it' added where unknowns aren't tolerated") }
                }
                old is TypeDefinition.Union && new is TypeDefinition.Union -> {
                    if (old.fallback && !new.fallback) breaks += Break(path, "union unknown fallback removed")
                    val variants = new.variants.associateBy { it.tag }
                    old.variants.forEach { variant ->
                        val match = variants[variant.tag] ?: return@forEach run { breaks += Break(path, "variant '${variant.tag}' removed") }
                        shape(variant.shape, match.shape, "$path<${variant.tag}>", tolerant = false)
                    }
                    if (!old.fallback) (new.variants.map { it.tag } - old.variants.map { it.tag }.toSet()).forEach {
                        breaks += Break(path, "variant '$it' added to a union without an unknown fallback")
                    }
                }
                else -> breaks += Break(path, "type changed from ${old.label()} to ${new.label()}")
            }
        }

        fun fields(old: TypeDefinition.Object, new: TypeDefinition.Object, path: String) {
            val fields = new.fields.associateBy { it.name }
            old.fields.forEach { field ->
                val match = fields[field.name] ?: return@forEach run { breaks += Break("$path.${field.name}", "field removed") }
                if (!field.required && match.required) breaks += Break("$path.${field.name}", "field became required")
                // Unknown enum values coerce to the default or null only at an object field (coerceInputValues).
                shape(field.shape, match.shape, "$path.${field.name}", tolerant = !field.required)
            }
            val names = old.fields.map { it.name }.toSet()
            new.fields.filter { it.name !in names && it.required }.forEach { breaks += Break("$path.${it.name}", "required field added") }
        }
    }
}

private fun TypeShape.label(): String = when (this) {
    TypeShape.Text -> "string"
    TypeShape.Flag -> "boolean"
    TypeShape.Integer -> "integer"
    TypeShape.Decimal -> "number"
    TypeShape.Json -> "json"
    is TypeShape.Ref -> "object or enum"
    is TypeShape.ListOf -> "list of ${element.label()}"
    is TypeShape.MapOf -> "map of ${value.label()}"
    is TypeShape.Nullable -> "nullable ${of.label()}"
}

private fun TypeDefinition.label() = when (this) {
    is TypeDefinition.Object -> "object"
    is TypeDefinition.Enumeration -> "enum"
    is TypeDefinition.Union -> "union"
}
