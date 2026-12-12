package kinuvo.protocol.schema

import kinuvo.protocol.Frame
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.ProtocolVersion
import kinuvo.protocol.WireError
import kinuvo.protocol.operation.Catalog
import kinuvo.protocol.operation.DeviceCall
import kinuvo.protocol.operation.ErrorTypeDescriptor
import kinuvo.protocol.operation.Event
import kinuvo.protocol.operation.EventDescriptor
import kinuvo.protocol.operation.JsonSchema
import kinuvo.protocol.operation.Operation
import kinuvo.protocol.operation.OperationDescriptor
import kinuvo.protocol.operation.OperationKind
import kinuvo.protocol.operation.PayloadDescriptor
import kinuvo.protocol.operation.PayloadSet
import kinuvo.protocol.operation.Payloads
import kinuvo.protocol.operation.Retry
import kinuvo.protocol.operation.Run
import kinuvo.protocol.operation.TypeDefinition
import kinuvo.protocol.operation.TypeShape
import kinuvo.protocol.operation.Unary
import kinuvo.protocol.operation.View
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The catalog as descriptors, what the compatibility check compares against the last release's copy: operations, events and
 * the [envelopes] that carry them, such as the WebSocket frame and the error. Payloads may share [definitions].
 */
@Serializable
data class CatalogSnapshot(
    val protocolVersion: Int,
    val operations: List<OperationDescriptor>,
    val events: List<EventDescriptor>,
    val definitions: Map<String, TypeDefinition> = emptyMap(),
    val envelopes: Map<String, PayloadDescriptor> = emptyMap(),
)

/** The committed contract documents under `protocol/schema/`, generated from the catalog. */
class SchemaDocuments(
    operations: List<Operation<*, *>> = Catalog.operations,
    events: List<Event<*>> = Catalog.events,
    private val version: Int = ProtocolVersion.Current,
) {
    private val operations = operations.sortedBy { it.name }
    private val events = events.sortedBy { it.name }

    private val payloads = PayloadSet()
    private val slots = this.operations.associate { operation -> operation.name to operation.slots().associate { (slot, serializer) -> slot to payloads.shape(serializer.descriptor) } }
    private val eventShapes = this.events.associate { it.name to payloads.shape(it.payload.descriptor) }
    private val wireError = payloads.shape(WireError.serializer().descriptor)
    private val envelopes = sortedMapOf("frame" to payloads.shape(Frame.serializer().descriptor), "wireError" to wireError)
    private val definitions = payloads.definitionsByKey.entries.sortedBy { it.key }

    /** The catalog's descriptors, their payloads sharing [CatalogSnapshot.definitions]. */
    val snapshot = CatalogSnapshot(
        version,
        this.operations.map { operation ->
            val descriptor = operation.descriptor
            val shapes = slots.getValue(operation.name).mapValues { PayloadDescriptor(it.value) }
            descriptor.copy(
                capabilities = descriptor.capabilities.sorted().toSet(),
                errors = descriptor.errors.copy(codes = descriptor.errors.codes.sorted().toSet()),
                payloads = when (descriptor.payloads) {
                    is Payloads.Unary -> Payloads.Unary(shapes.getValue("params"), shapes.getValue("result"))
                    is Payloads.View -> Payloads.View(shapes.getValue("params"), shapes.getValue("snapshot"), shapes.getValue("delta"))
                    is Payloads.Run -> Payloads.Run(shapes.getValue("params"), shapes.getValue("event"))
                    is Payloads.DeviceCall -> Payloads.DeviceCall(shapes.getValue("request"), shapes.getValue("reply"))
                },
            )
        },
        this.events.map { it.descriptor.copy(payload = PayloadDescriptor(eventShapes.getValue(it.name)), capabilities = it.capabilities.sorted().toSet()) },
        definitions.associate { it.key to it.value },
        envelopes.mapValues { PayloadDescriptor(it.value) },
    )

    /** Relative path to content, for every generated file. */
    fun files(): Map<String, String> = linkedMapOf(
        CATALOG to render(ProtocolJson.encodeToJsonElement(CatalogSnapshot.serializer(), snapshot)),
        "json-schema.json" to render(jsonSchema()),
        "openapi.json" to render(openApi()),
        "mcp-tools.json" to render(mcpTools()),
    )

    /** One JSON Schema bundle: every operation's payloads and every event's, over shared `$defs`. */
    fun jsonSchema(): JsonObject = buildJsonObject {
        val refs = "#/\$defs/"
        put("\$schema", JsonSchema.DIALECT)
        put("\$id", "urn:kinuvo:protocol:$version")
        put("title", "Kinuvo protocol $version")
        putJsonObject("operations") {
            operations.forEach { operation ->
                val descriptor = operation.descriptor
                putJsonObject(operation.name) {
                    put("kind", descriptor.kind.name)
                    capabilities(descriptor.capabilities.map { it.name })
                    putJsonObject("errors") { put("type", descriptor.errors.name); codes(descriptor.errors) }
                    put("since", descriptor.since)
                    descriptor.retry?.let { put("retry", it.name) }
                    descriptor.deprecated?.let { putJsonObject("deprecated") { put("since", it.since); put("reason", it.reason) } }
                    if (descriptor.sensitive) put("sensitive", true)
                    slots.getValue(operation.name).forEach { (slot, shape) -> put(slot, JsonSchema.shape(shape, refs)) }
                }
            }
        }
        putJsonObject("events") {
            events.forEach { event ->
                putJsonObject(event.name) {
                    capabilities(event.capabilities.map { it.name })
                    put("since", event.since)
                    event.deprecated?.let { putJsonObject("deprecated") { put("since", it.since); put("reason", it.reason) } }
                    put("payload", JsonSchema.shape(eventShapes.getValue(event.name), refs))
                }
            }
        }
        putJsonObject("envelopes") { envelopes.forEach { (name, shape) -> put(name, JsonSchema.shape(shape, refs)) } }
        putJsonObject("\$defs") { definitions(refs) }
    }

    /** The operations as the HTTP gateway exposes them (ADR 0053): unary as POST, views and runs as SSE, Device calls as webhooks. */
    fun openApi(): JsonObject = buildJsonObject {
        val refs = "#/components/schemas/"
        put("openapi", "3.1.1")
        putJsonObject("info") {
            put("title", "Kinuvo Server")
            put("version", "$version")
            put("description", "Generated from the operation catalog. Each SSE `data` line is one JSON value of the schema its event name maps to in `x-kinuvo-events`.")
        }
        put("jsonSchemaDialect", JsonSchema.DIALECT)
        putJsonObject("paths") {
            operations.filter { it.kind != OperationKind.DeviceCall }.forEach { operation ->
                val shapes = slots.getValue(operation.name)
                putJsonObject("/operations/${operation.name}") {
                    putJsonObject("post") {
                        operationFields(operation, refs)
                        jsonBody("requestBody", shapes.getValue("params"), refs)
                        putJsonObject("responses") {
                            when (operation) {
                                is Unary<*, *, *> -> putJsonObject("200") { put("description", "The result"); jsonContent(shapes.getValue("result"), refs) }
                                is View<*, *, *, *> -> stream("200", "A snapshot, then deltas", mapOf("snapshot" to shapes.getValue("snapshot"), "delta" to shapes.getValue("delta")), refs)
                                is Run<*, *, *> -> stream("200", "The run's events", mapOf("event" to shapes.getValue("event")), refs)
                                is DeviceCall<*, *, *> -> error("Device calls are webhooks")
                            }
                            putJsonObject("default") { put("description", "A WireError"); jsonContent(wireError, refs) }
                        }
                    }
                }
            }
            putJsonObject("/events") {
                putJsonObject("get") {
                    put("operationId", "events")
                    put("summary", "The caller's event stream; each event reaches callers holding its capabilities")
                    putJsonArray("security") { add(buildJsonObject { putJsonArray("bearer") {} }) }
                    putJsonObject("responses") {
                        stream("200", "Server-sent events", events.associate { it.name to eventShapes.getValue(it.name) }, refs)
                        putJsonObject("default") { put("description", "A WireError"); jsonContent(wireError, refs) }
                    }
                }
            }
        }
        putJsonObject("webhooks") {
            operations.filterIsInstance<DeviceCall<*, *, *>>().forEach { operation ->
                val shapes = slots.getValue(operation.name)
                putJsonObject(operation.name) {
                    putJsonObject("post") {
                        operationFields(operation, refs)
                        put("description", "Sent to the Device's receiving stream; the Device answers with the reply.")
                        jsonBody("requestBody", shapes.getValue("request"), refs)
                        putJsonObject("responses") { putJsonObject("200") { put("description", "The reply"); jsonContent(shapes.getValue("reply"), refs) } }
                    }
                }
            }
        }
        putJsonObject("components") {
            putJsonObject("schemas") { definitions(refs) }
            putJsonObject("securitySchemes") {
                putJsonObject("bearer") {
                    put("type", "http"); put("scheme", "bearer")
                    put("description", "A capability-scoped token; an operation's security roles are the capabilities it requires.")
                }
            }
        }
    }

    /**
     * MCP tool definitions for every query and command. The MCP gateway serves an Agent's tools today, not catalog operations,
     * so these describe what a catalog-driven MCP gateway would expose.
     */
    fun mcpTools(): JsonObject = buildJsonObject {
        putJsonArray("tools") {
            operations.filterIsInstance<Unary<*, *, *>>().forEach { operation ->
                val descriptor = operation.descriptor
                val payloads = descriptor.payloads as Payloads.Unary
                add(buildJsonObject {
                    put("name", operation.name)
                    put("description", "Kinuvo ${operation.kind.name.lowercase()} `${operation.name}`.")
                    put("inputSchema", objectSchema(payloads.params.root, payloads.params.definitions))
                    if (payloads.result.root.objectDefinition(payloads.result.definitions) != null)
                        put("outputSchema", objectSchema(payloads.result.root, payloads.result.definitions))
                    putJsonObject("annotations") {
                        put("readOnlyHint", operation.kind == OperationKind.Query)
                        if (operation.kind == OperationKind.Command) put("idempotentHint", operation.retry == Retry.Idempotent)
                    }
                    putJsonObject("_meta") {
                        put("kinuvo/capabilities", JsonArray(descriptor.capabilities.map { it.name }.sorted().map(::JsonPrimitive)))
                        put("kinuvo/errors", JsonArray(descriptor.errors.codes.sorted().map(::JsonPrimitive)))
                        operation.retry?.let { put("kinuvo/retry", it.name) }
                    }
                })
            }
        }
    }

    /** MCP wants an object schema at the top: an object type is inlined, anything else is wrapped as `value`. */
    private fun objectSchema(root: TypeShape, definitions: Map<String, TypeDefinition>): JsonObject = buildJsonObject {
        val refs = "#/\$defs/"
        val inline = root.objectDefinition(definitions)
        val top = if (inline != null) JsonSchema.definition(inline, refs) else buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { put("value", JsonSchema.shape(root, refs)) }
            putJsonArray("required") { add(JsonPrimitive("value")) }
        }
        top.forEach { (key, value) -> put(key, value) }
        if (definitions.isNotEmpty()) putJsonObject("\$defs") {
            definitions.entries.sortedBy { it.key }.forEach { (key, definition) -> put(JsonSchema.defName(key), JsonSchema.definition(definition, refs)) }
        }
    }

    private fun TypeShape.objectDefinition(definitions: Map<String, TypeDefinition>) = (this as? TypeShape.Ref)?.let { definitions[it.name] as? TypeDefinition.Object }

    private fun JsonObjectBuilder.operationFields(operation: Operation<*, *>, refs: String) {
        val descriptor = operation.descriptor
        put("operationId", operation.name)
        putJsonArray("tags") { add(JsonPrimitive(descriptor.errors.name)) }
        put("summary", "${operation.kind} ${operation.name}")
        putJsonArray("security") { add(buildJsonObject { put("bearer", JsonArray(descriptor.capabilities.map { it.name }.sorted().map(::JsonPrimitive))) }) }
        if (descriptor.deprecated != null) put("deprecated", true)
        put("x-kinuvo-kind", descriptor.kind.name)
        put("x-kinuvo-since", descriptor.since)
        descriptor.retry?.let { put("x-kinuvo-retry", it.name) }
        put("x-kinuvo-error-codes", JsonArray(descriptor.errors.codes.sorted().map(::JsonPrimitive)))
    }

    private fun JsonObjectBuilder.jsonBody(key: String, shape: TypeShape, refs: String) = putJsonObject(key) {
        put("required", true)
        jsonContent(shape, refs)
    }

    private fun JsonObjectBuilder.jsonContent(shape: TypeShape, refs: String) = putJsonObject("content") {
        putJsonObject("application/json") { put("schema", JsonSchema.shape(shape, refs)) }
    }

    private fun JsonObjectBuilder.stream(status: String, description: String, events: Map<String, TypeShape>, refs: String) = putJsonObject(status) {
        put("description", description)
        putJsonObject("content") {
            putJsonObject("text/event-stream") {
                putJsonObject("schema") { put("type", "string") }
                putJsonObject("x-kinuvo-events") { events.forEach { (name, shape) -> put(name, JsonSchema.shape(shape, refs)) } }
            }
        }
    }

    private fun JsonObjectBuilder.definitions(refs: String) = definitions.forEach { (key, definition) -> put(JsonSchema.defName(key), JsonSchema.definition(definition, refs)) }

    private fun JsonObjectBuilder.capabilities(names: List<String>) = put("capabilities", JsonArray(names.sorted().map(::JsonPrimitive)))

    private fun JsonObjectBuilder.codes(errors: ErrorTypeDescriptor) = put("codes", JsonArray(errors.codes.sorted().map(::JsonPrimitive)))

    companion object {
        const val CATALOG = "catalog.json"
        const val RELEASED = "released/$CATALOG"

        private val pretty = Json(ProtocolJson) { prettyPrint = true; prettyPrintIndent = "  " }

        fun render(element: JsonElement) = pretty.encodeToString(JsonElement.serializer(), element) + "\n"

        fun readSnapshot(text: String) = ProtocolJson.decodeFromString(CatalogSnapshot.serializer(), text)
    }
}

private fun Operation<*, *>.slots(): List<Pair<String, KSerializer<*>>> = when (this) {
    is Unary<*, *, *> -> listOf("params" to params, "result" to result)
    is View<*, *, *, *> -> listOf("params" to params, "snapshot" to snapshot, "delta" to delta)
    is Run<*, *, *> -> listOf("params" to params, "event" to event)
    is DeviceCall<*, *, *> -> listOf("request" to params, "reply" to reply)
}
