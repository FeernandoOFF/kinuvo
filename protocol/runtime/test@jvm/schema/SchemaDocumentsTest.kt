package kinuvo.protocol.schema

import java.nio.file.Files
import kinuvo.protocol.connection.CatalogVersion
import com.networknt.schema.InputFormat
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolVersion
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.capability.ServerFeature
import kinuvo.protocol.capability.ServerFeatures
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.operation.Catalog
import kinuvo.protocol.operation.JsonSchema
import kinuvo.protocol.operation.OperationKind
import kinuvo.protocol.operation.TypeDefinition
import kinuvo.protocol.operation.TypeShape
import kinuvo.protocol.operation.toPayload
import kinuvo.protocol.session.SessionEntry
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
private sealed interface Sealed {
    @Serializable @SerialName("one") data object One : Sealed
}

private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)

private fun errors(schema: JsonObject, json: String) = factory.getSchema(schema.toString()).validate(json, InputFormat.JSON)

val SchemaDocumentsTest by testSuite {
    test("generation is deterministic") {
        assertEquals(SchemaDocuments().files(), SchemaDocuments().files())
    }

    test("an HTTP catalog major change resets compatibility and the recorded baseline") {
        val directory = Files.createTempDirectory("kinuvo-schema-baseline").toFile()
        try {
            val released = SchemaDocuments()
            assertEquals(emptyList(), SchemaFiles(directory, released).run("release"))
            val removed = SchemaDocuments(operations = emptyList(), events = emptyList())
            assertTrue(Compatibility.breaks(released.snapshot, removed.snapshot).isNotEmpty())
            val next = SchemaDocuments(operations = emptyList(), events = emptyList(), catalogMajor = CatalogVersion.Current + 1)
            assertEquals(emptyList(), Compatibility.breaks(released.snapshot, next.snapshot))
            assertEquals(emptyList(), SchemaFiles(directory, next).run("generate"))
            assertEquals(next.snapshot, SchemaDocuments.readSnapshot(directory.resolve(SchemaDocuments.RELEASED).readText()))
        } finally { directory.deleteRecursively() }
    }

    test("a WebSocket version change preserves the HTTP baseline and still reports removals") {
        val directory = Files.createTempDirectory("kinuvo-schema-baseline").toFile()
        try {
            val released = SchemaDocuments()
            assertEquals(emptyList(), SchemaFiles(directory, released).run("release"))
            val next = SchemaDocuments(operations = emptyList(), version = ProtocolVersion.Current + 1)
            val files = SchemaFiles(directory, next)
            assertEquals(released.files().getValue(SchemaDocuments.CATALOG), files.expected(release = false).getValue(SchemaDocuments.RELEASED))
            assertTrue(files.run("generate").any { "operation removed" in it })
            assertEquals(released.snapshot, SchemaDocuments.readSnapshot(directory.resolve(SchemaDocuments.RELEASED).readText()))
            assertTrue(files.run("check").any { "operation removed" in it })
        } finally { directory.deleteRecursively() }
    }

    test("a union has an unknown fallback only when the module reads unknown variants") {
        val entries = SessionEntry.serializer().descriptor.toPayload()
        assertTrue((entries.definitions.getValue(SessionEntry.serializer().descriptor.serialName) as TypeDefinition.Union).fallback)
        val sealed = Sealed.serializer().descriptor.toPayload()
        assertFalse((sealed.definitions.getValue(Sealed.serializer().descriptor.serialName) as TypeDefinition.Union).fallback)
    }

    test("encoded payloads validate against their schema, unknown Session entries included, and a known one missing a field does not") {
        val entries = JsonSchema.of(SessionEntry.serializer().descriptor.toPayload())
        val message = ProtocolJson.encodeToString(SessionEntry.serializer(), SessionEntry.UserMessage("hi"))
        assertEquals(emptySet(), errors(entries, message))
        assertTrue(errors(entries, """{"type":"user"}""").isNotEmpty())
        val unknown = ProtocolJson.encodeToString(SessionEntry.serializer(), SessionEntry.Unknown(buildJsonObject { put("type", "future_entry"); put("text", "hi") }))
        assertEquals(emptySet(), errors(entries, unknown))
        val error = JsonSchema.of(WireError.serializer().descriptor.toPayload())
        assertEquals(emptySet(), errors(error, ProtocolJson.encodeToString(WireError.serializer(), WireError("not_found", "No agent"))))
    }

    test("a KnownEnumSet is a list whose readers drop unknown values") {
        assertEquals(TypeShape.ListOf(TypeShape.Ref(ServerFeature.serializer().descriptor.serialName), dropsUnknown = true), ServerFeatures.descriptor.toPayload().root)
    }

    test("the snapshot and bundle carry the envelopes no operation references") {
        val documents = SchemaDocuments()
        assertTrue(documents.snapshot.envelopes.keys.containsAll(setOf("frame", "wireError", "connection", "streamOpened", "viewEvent", "deviceCallAnswer")))
        assertEquals(documents.snapshot.envelopes.keys, documents.jsonSchema().getValue("envelopes").jsonObject.keys)
    }

    test("the bundle covers every operation and event, and its references resolve") {
        val bundle = SchemaDocuments().jsonSchema()
        assertEquals(Catalog.operations.map { it.name }.toSet(), bundle.getValue("operations").jsonObject.keys)
        assertEquals(Catalog.events.map { it.name }.toSet(), bundle.getValue("events").jsonObject.keys)
        val definitions = bundle.getValue("\$defs").jsonObject.keys
        val refs = Regex("\"\\\$ref\":\"#/\\\$defs/([^\"]+)\"").findAll(bundle.toString()).map { it.groupValues[1] }.toSet()
        assertEquals(emptySet(), refs - definitions)
    }

    test("OpenAPI describes bootstrap, unary calls and shared SSE views and Device calls") {
        val openApi = SchemaDocuments().openApi()
        val paths = openApi.getValue("paths").jsonObject
        val unary = Catalog.operations.filter { it.kind == OperationKind.Query || it.kind == OperationKind.Command }
        assertEquals(unary.map { "/operations/${it.name}" }.toSet() + setOf("/auth/device", "/catalog", "/events", "/events/{id}/close", "/device-calls/{id}", "/agui/agents/{agent}/sessions/{session}"), paths.keys)
        assertFalse("/operations/connect" in paths)
        assertFalse("webhooks" in openApi)
        val stream = paths.getValue("/events").jsonObject.getValue("get").jsonObject
        assertEquals(Catalog.operations.filter { it.kind == OperationKind.View }.map { it.name }.toSet(), stream.getValue("x-kinuvo-views").jsonObject.keys)
        assertEquals(Catalog.operations.filter { it.kind == OperationKind.DeviceCall }.map { it.name }.toSet(), stream.getValue("x-kinuvo-device-calls").jsonObject.keys)
        val events = stream.getValue("responses").jsonObject.getValue("200").jsonObject.getValue("content").jsonObject.getValue("text/event-stream").jsonObject.getValue("x-kinuvo-events").jsonObject
        assertEquals(setOf(StreamEvents.Opened, StreamEvents.Snapshot, StreamEvents.Delta, StreamEvents.ViewFailed, StreamEvents.Event, StreamEvents.DeviceCall, StreamEvents.Closed), events.keys)
    }

    test("OpenAPI describes stream binding, request ids and optional resume headers") {
        val paths = SchemaDocuments().openApi().getValue("paths").jsonObject
        fun parameters(path: String, method: String = "post") = paths.getValue(path).jsonObject.getValue(method).jsonObject
            .getValue("parameters").jsonArray.map { it.jsonObject }.associateBy { it.getValue("name").jsonPrimitive.content }
        fun header(path: String, name: String, required: Boolean, method: String = "post") {
            val parameter = parameters(path, method).getValue(name)
            assertEquals("header", parameter.getValue("in").jsonPrimitive.content)
            assertEquals(required.toString(), parameter.getValue("required").jsonPrimitive.content, "$path $name")
            assertEquals("string", parameter.getValue("schema").jsonObject.getValue("type").jsonPrimitive.content)
        }
        val required = setOf(
            "client.presence", "session.subscribe", "surfaces.catalogs", "artifact.state.watch", "artifact.state.set",
            "voice.call.start", "screens.open", "screens.watch", "screens.ack", "screens.control", "screens.input",
        )
        Catalog.operations.filter { it.kind == OperationKind.Query || it.kind == OperationKind.Command }.forEach { operation ->
            header("/operations/${operation.name}", StreamEvents.StreamHeader, operation.name in required)
            header("/operations/${operation.name}", StreamEvents.RequestHeader, false)
        }
        header("/device-calls/{id}", StreamEvents.StreamHeader, true)
        assertEquals("path", parameters("/device-calls/{id}").getValue("id").getValue("in").jsonPrimitive.content)
        header("/events", "Last-Event-ID", false, "get")
        header("/events", StreamEvents.ReplaceHeader, false, "get")
        assertEquals(setOf(StreamEvents.ViewsParameter, StreamEvents.EventsParameter, "Last-Event-ID", StreamEvents.ReplaceHeader), parameters("/events", "get").keys)
    }

    test("every MCP tool is a query or command with an object input schema") {
        val tools = SchemaDocuments().mcpTools().getValue("tools").jsonArray.map { it.jsonObject }
        val unary = Catalog.operations.filter { it.kind == OperationKind.Query || it.kind == OperationKind.Command }.map { it.name }
        assertEquals(unary.sorted(), tools.map { it.getValue("name").jsonPrimitive.content })
        tools.forEach { assertEquals("object", it.getValue("inputSchema").jsonObject.getValue("type").jsonPrimitive.content, it.toString().take(200)) }
    }
}
