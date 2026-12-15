package kinuvo.protocol.schema

import kinuvo.protocol.artifact.ArtifactOperations
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.surface.SurfaceOperations
import kinuvo.protocol.voice.VoiceOperations
import kinuvo.protocol.Frame
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.ProtocolVersion
import kinuvo.protocol.WireError
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.RunAgentInput
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.BootstrapResult
import kinuvo.protocol.connection.CatalogVersion
import kinuvo.protocol.connection.ConnectionDescription
import kinuvo.protocol.runtime.DeviceCallAnswer
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamOpened
import kinuvo.protocol.runtime.ViewEvent
import kinuvo.protocol.runtime.ViewFailed
import kinuvo.protocol.runtime.ViewRequest
import kinuvo.protocol.runtime.DeviceCall as RuntimeDeviceCall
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
    val catalogMajor: Int = CatalogVersion.Current,
)

/** The committed contract documents under `protocol/schema/`, generated from the catalog. */
class SchemaDocuments(
    operations: List<Operation<*, *>> = Catalog.operations,
    events: List<Event<*>> = Catalog.events,
    private val version: Int = ProtocolVersion.Current,
    private val catalogMajor: Int = CatalogVersion.Current,
) {
    private val operations = operations.sortedBy { it.name }
    private val events = events.sortedBy { it.name }

    private val payloads = PayloadSet()
    private val slots = this.operations.associate { operation -> operation.name to operation.slots().associate { (slot, serializer) -> slot to payloads.shape(serializer.descriptor) } }
    private val eventShapes = this.events.associate { it.name to payloads.shape(it.payload.descriptor) }
    private val wireError = payloads.shape(WireError.serializer().descriptor)
    private val envelopes = sortedMapOf(
        "frame" to payloads.shape(Frame.serializer().descriptor), "wireError" to wireError,
        "bootstrapParams" to payloads.shape(BootstrapParams.serializer().descriptor),
        "bootstrapResult" to payloads.shape(BootstrapResult.serializer().descriptor),
        "connection" to payloads.shape(ConnectionDescription.serializer().descriptor),
        "streamOpened" to payloads.shape(StreamOpened.serializer().descriptor),
        "viewRequest" to payloads.shape(ViewRequest.serializer().descriptor),
        "viewEvent" to payloads.shape(ViewEvent.serializer().descriptor),
        "viewFailed" to payloads.shape(ViewFailed.serializer().descriptor),
        "serverEvent" to payloads.shape(ServerEvent.serializer().descriptor),
        "deviceCall" to payloads.shape(RuntimeDeviceCall.serializer().descriptor),
        "deviceCallAnswer" to payloads.shape(DeviceCallAnswer.serializer().descriptor),
        "runInput" to payloads.shape(RunAgentInput.serializer().descriptor),
        "runEvent" to payloads.shape(AgUiEvent.serializer().descriptor),
    )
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
        catalogMajor = catalogMajor,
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
        put("\$id", "urn:kinuvo:catalog:$catalogMajor:protocol:$version")
        put("title", "Kinuvo catalog $catalogMajor, protocol $version")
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

    /** The HTTP gateway's bootstrap, unary calls and shared SSE stream (ADR 0053). */
    fun openApi(): JsonObject = buildJsonObject {
        val refs = "#/components/schemas/"
        put("openapi", "3.1.1")
        putJsonObject("info") {
            put("title", "Kinuvo Server")
            put("version", "$catalogMajor")
            put("description", "Generated from the operation catalog. Views and Device calls share GET /events; Session runs use the AG-UI route.")
        }
        put("jsonSchemaDialect", JsonSchema.DIALECT)
        putJsonObject("paths") {
            operations.filterIsInstance<Unary<*, *, *>>().forEach { operation ->
                val shapes = slots.getValue(operation.name)
                putJsonObject("/operations/${operation.name}") {
                    putJsonObject("post") {
                        operationFields(operation, refs)
                        putJsonArray("parameters") {
                            add(headerParameter(StreamEvents.StreamHeader, operation.name in streamRequired, "The caller's connected event stream id, received in kinuvo:stream. Required for stream-bound state; device.tools elects this stream to receive Device calls."))
                            add(headerParameter(StreamEvents.RequestHeader, false, "Caller-generated request id. With Kinuvo-Stream, voice.transcribe and voice.synthesize can be cancelled by voice.cancel using this id."))
                        }
                        jsonBody("requestBody", shapes.getValue("params"), refs)
                        putJsonObject("responses") {
                            putJsonObject("200") { put("description", "The result"); jsonContent(shapes.getValue("result"), refs) }
                            putJsonObject("default") { put("description", "A WireError"); jsonContent(wireError, refs) }
                        }
                    }
                }
            }
            putJsonObject("/auth/device") {
                putJsonObject("post") {
                    put("operationId", "bootstrap")
                    jsonBody("requestBody", envelopes.getValue("bootstrapParams"), refs)
                    putJsonObject("responses") {
                        putJsonObject("200") { put("description", "The credential and connection catalog"); jsonContent(envelopes.getValue("bootstrapResult"), refs) }
                        putJsonObject("default") { put("description", "A WireError"); jsonContent(wireError, refs) }
                    }
                }
            }
            putJsonObject("/catalog") {
                putJsonObject("get") {
                    put("operationId", "catalog")
                    bearer()
                    putJsonArray("parameters") { add(buildJsonObject {
                        put("name", CatalogVersion.Header); put("in", "header"); put("required", true)
                        putJsonObject("schema") { put("type", "integer"); put("const", catalogMajor) }
                    }) }
                    putJsonObject("responses") {
                        putJsonObject("200") { put("description", "The connection catalog"); jsonContent(envelopes.getValue("connection"), refs) }
                        putJsonObject("default") { put("description", "A WireError"); jsonContent(wireError, refs) }
                    }
                }
            }
            putJsonObject("/events") {
                putJsonObject("get") {
                    put("operationId", "events")
                    put("summary", "The caller's shared event stream")
                    bearer()
                    putJsonArray("parameters") {
                        add(headerParameter("Last-Event-ID", false, "The last SSE event id (stream:sequence), to resume a dropped connection and replay missed events."))
                        add(headerParameter(StreamEvents.ReplaceHeader, false, "On a fresh connection, the caller's previous stream id to retire before opening its replacement."))
                        add(buildJsonObject {
                            put("name", StreamEvents.ViewsParameter); put("in", "query")
                            putJsonObject("content") { putJsonObject("application/json") {
                                putJsonObject("schema") { put("type", "array"); put("items", JsonSchema.shape(envelopes.getValue("viewRequest"), refs)) }
                            } }
                        })
                        add(buildJsonObject {
                            put("name", StreamEvents.EventsParameter); put("in", "query")
                            putJsonObject("content") { putJsonObject("application/json") {
                                putJsonObject("schema") { put("type", "array"); putJsonObject("items") { put("type", "string") } }
                            } }
                        })
                    }
                    putJsonObject("x-kinuvo-views") { operations.filterIsInstance<View<*, *, *, *>>().forEach { operation ->
                        putJsonObject(operation.name) { slots.getValue(operation.name).forEach { (slot, shape) -> put(slot, JsonSchema.shape(shape, refs)) } }
                    } }
                    putJsonObject("x-kinuvo-device-calls") { operations.filterIsInstance<DeviceCall<*, *, *>>().forEach { operation ->
                        putJsonObject(operation.name) { slots.getValue(operation.name).forEach { (slot, shape) -> put(slot, JsonSchema.shape(shape, refs)) } }
                    } }
                    putJsonObject("x-kinuvo-event-payloads") { eventShapes.forEach { (name, shape) -> put(name, JsonSchema.shape(shape, refs)) } }
                    putJsonObject("responses") {
                        stream("200", "Server-sent events", mapOf(
                            StreamEvents.Opened to envelopes.getValue("streamOpened"),
                            StreamEvents.Snapshot to envelopes.getValue("viewEvent"),
                            StreamEvents.Delta to envelopes.getValue("viewEvent"),
                            StreamEvents.ViewFailed to envelopes.getValue("viewFailed"),
                            StreamEvents.Event to envelopes.getValue("serverEvent"),
                            StreamEvents.DeviceCall to envelopes.getValue("deviceCall"),
                            StreamEvents.Closed to wireError,
                        ), refs)
                        putJsonObject("default") { put("description", "A WireError"); jsonContent(wireError, refs) }
                    }
                }
            }
            putJsonObject("/device-calls/{id}") {
                putJsonObject("post") {
                    put("operationId", "answerDeviceCall"); bearer()
                    putJsonArray("parameters") {
                        add(pathParameter("id"))
                        add(headerParameter(StreamEvents.StreamHeader, true, "The id of the stream that received this Device call."))
                    }
                    jsonBody("requestBody", envelopes.getValue("deviceCallAnswer"), refs)
                    putJsonObject("responses") {
                        putJsonObject("200") { put("description", "Answer accepted as an empty JSON object") }
                        putJsonObject("default") { put("description", "A WireError"); jsonContent(wireError, refs) }
                    }
                }
            }
            putJsonObject("/events/{id}/close") {
                putJsonObject("post") {
                    put("operationId", "closeStream"); bearer()
                    putJsonArray("parameters") { add(pathParameter("id")) }
                    putJsonObject("responses") { putJsonObject("204") { put("description", "Stream closed") } }
                }
            }
            putJsonObject("/agui/agents/{agent}/sessions/{session}") {
                putJsonObject("post") {
                    put("operationId", "runSession"); bearer()
                    putJsonArray("parameters") { add(pathParameter("agent")); add(pathParameter("session")) }
                    jsonBody("requestBody", envelopes.getValue("runInput"), refs)
                    putJsonObject("responses") {
                        stream("200", "AG-UI events", mapOf("message" to envelopes.getValue("runEvent")), refs)
                        putJsonObject("default") { put("description", "A WireError"); jsonContent(wireError, refs) }
                    }
                }
            }
        }
        putJsonObject("components") {
            putJsonObject("schemas") { definitions(refs) }
            putJsonObject("securitySchemes") {
                putJsonObject("bearer") { put("type", "http"); put("scheme", "bearer") }
            }
        }
    }

    private fun JsonObjectBuilder.bearer() = putJsonArray("security") { add(buildJsonObject { putJsonArray("bearer") {} }) }

    private fun pathParameter(name: String) = buildJsonObject {
        put("name", name); put("in", "path"); put("required", true)
        putJsonObject("schema") { put("type", "string") }
    }

    private fun headerParameter(name: String, required: Boolean, description: String) = buildJsonObject {
        put("name", name); put("in", "header"); put("required", required); put("description", description)
        putJsonObject("schema") { put("type", "string"); put("minLength", 1) }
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

        private val streamRequired = setOf(
            DeviceOperations.Presence, SessionOperations.Subscribe, SurfaceOperations.Catalogs,
            ArtifactOperations.WatchState, ArtifactOperations.SetState, VoiceOperations.CallStart,
            ScreenOperations.Open, ScreenOperations.Watch, ScreenOperations.Ack, ScreenOperations.Control, ScreenOperations.Input,
        ).map { it.name }.toSet()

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
