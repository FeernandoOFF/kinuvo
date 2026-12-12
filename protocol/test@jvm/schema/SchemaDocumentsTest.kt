package kinuvo.protocol.schema

import com.networknt.schema.InputFormat
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.capability.ServerFeature
import kinuvo.protocol.capability.ServerFeatures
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
        assertEquals(setOf("frame", "wireError"), documents.snapshot.envelopes.keys)
        assertEquals(setOf("frame", "wireError"), documents.jsonSchema().getValue("envelopes").jsonObject.keys)
    }

    test("the bundle covers every operation and event, and its references resolve") {
        val bundle = SchemaDocuments().jsonSchema()
        assertEquals(Catalog.operations.map { it.name }.toSet(), bundle.getValue("operations").jsonObject.keys)
        assertEquals(Catalog.events.map { it.name }.toSet(), bundle.getValue("events").jsonObject.keys)
        val definitions = bundle.getValue("\$defs").jsonObject.keys
        val refs = Regex("\"\\\$ref\":\"#/\\\$defs/([^\"]+)\"").findAll(bundle.toString()).map { it.groupValues[1] }.toSet()
        assertEquals(emptySet(), refs - definitions)
    }

    test("OpenAPI has a POST per operation but Device calls, which are webhooks") {
        val openApi = SchemaDocuments().openApi()
        val calls = Catalog.operations.filter { it.kind == OperationKind.DeviceCall }.map { it.name }.toSet()
        val paths = openApi.getValue("paths").jsonObject.keys
        assertEquals(Catalog.operations.map { "/operations/${it.name}" }.filter { it.removePrefix("/operations/") !in calls }.toSet() + "/events", paths)
        assertEquals(calls, openApi.getValue("webhooks").jsonObject.keys)
    }

    test("every MCP tool is a query or command with an object input schema") {
        val tools = SchemaDocuments().mcpTools().getValue("tools").jsonArray.map { it.jsonObject }
        val unary = Catalog.operations.filter { it.kind == OperationKind.Query || it.kind == OperationKind.Command }.map { it.name }
        assertEquals(unary.sorted(), tools.map { it.getValue("name").jsonPrimitive.content })
        tools.forEach { assertEquals("object", it.getValue("inputSchema").jsonObject.getValue("type").jsonPrimitive.content, it.toString().take(200)) }
    }
}
