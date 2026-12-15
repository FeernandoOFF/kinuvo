package kinuvo.protocol.operation

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** JSON Schema (2020-12) for payloads as [ProtocolJson][kinuvo.protocol.ProtocolJson] reads and writes them. */
object JsonSchema {
    const val DIALECT = "https://json-schema.org/draft/2020-12/schema"
    private const val DISCRIMINATOR = "type"

    /** A definition key as a JSON Pointer segment; `#` marks other instantiations of a generic type. */
    fun defName(key: String) = key.replace('#', '-')

    /** A self-contained schema for [payload]. */
    fun of(payload: PayloadDescriptor): JsonObject = buildJsonObject {
        put("\$schema", DIALECT)
        shape(payload.root, "#/\$defs/").forEach { (key, value) -> put(key, value) }
        if (payload.definitions.isNotEmpty()) putJsonObject("\$defs") {
            payload.definitions.entries.sortedBy { it.key }.forEach { (key, definition) -> put(defName(key), definition(definition, "#/\$defs/")) }
        }
    }

    /** The schema of [shape], whose references resolve under [refBase]. */
    fun shape(shape: TypeShape, refBase: String): JsonObject = when (shape) {
        TypeShape.Text -> type("string")
        TypeShape.Flag -> type("boolean")
        TypeShape.Integer -> type("integer")
        TypeShape.Decimal -> type("number")
        TypeShape.Json -> JsonObject(emptyMap())
        is TypeShape.Ref -> buildJsonObject { put("\$ref", refBase + defName(shape.name)) }
        is TypeShape.ListOf -> buildJsonObject { put("type", "array"); put("items", shape(shape.element, refBase)) }
        is TypeShape.MapOf -> buildJsonObject {
            put("type", "object")
            if (shape.key is TypeShape.Ref) put("propertyNames", shape(shape.key, refBase))
            put("additionalProperties", shape(shape.value, refBase))
        }
        is TypeShape.Nullable -> buildJsonObject { putJsonArray("anyOf") { add(shape(shape.of, refBase)); add(type("null")) } }
    }

    /**
     * The schema of [definition]. Unknown keys are allowed, as readers ignore them; a field is required unless it has a default
     * or is nullable, since absent nullable fields read as null.
     */
    fun definition(definition: TypeDefinition, refBase: String): JsonObject = when (definition) {
        is TypeDefinition.Object -> buildJsonObject {
            put("type", "object")
            if (definition.fields.isNotEmpty()) putJsonObject("properties") {
                definition.fields.forEach { put(it.name, shape(it.shape, refBase)) }
            }
            val required = definition.fields.filter { it.required }
            if (required.isNotEmpty()) put("required", JsonArray(required.map { JsonPrimitive(it.name) }))
        }
        is TypeDefinition.Enumeration -> buildJsonObject {
            put("type", "string")
            put("enum", JsonArray(definition.values.map(::JsonPrimitive)))
        }
        is TypeDefinition.Union -> buildJsonObject {
            put("oneOf", buildJsonArray {
                definition.variants.forEach { variant ->
                    add(buildJsonObject {
                        shape(variant.shape, refBase).forEach { (key, value) -> put(key, value) }
                        putJsonObject("properties") { putJsonObject(DISCRIMINATOR) { put("const", variant.tag) } }
                        putJsonArray("required") { add(JsonPrimitive(DISCRIMINATOR)) }
                    })
                }
                if (definition.fallback) add(unknownVariant(definition.variants.map { it.tag }))
            })
        }
    }

    /** A variant this build doesn't know, which a reader with a fallback keeps: any object whose tag isn't one of [known]. */
    private fun unknownVariant(known: List<String>) = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject(DISCRIMINATOR) {
                put("type", "string")
                putJsonObject("not") { put("enum", JsonArray(known.map(::JsonPrimitive))) }
            }
        }
        putJsonArray("required") { add(JsonPrimitive(DISCRIMINATOR)) }
    }

    private fun type(name: String) = buildJsonObject { put("type", name) }
}

/** Whether a reader needs the field: it has no default and isn't nullable. */
val Field.required get() = !optional && shape !is TypeShape.Nullable
