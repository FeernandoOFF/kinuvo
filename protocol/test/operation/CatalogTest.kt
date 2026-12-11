package kinuvo.protocol.operation

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.ProtocolVersion
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.knowledge.KnowledgeError
import kinuvo.protocol.knowledge.KnowledgeOperations
import kotlinx.serialization.builtins.ListSerializer
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val CatalogTest by testSuite {
    test("operation names are unique") {
        val names = Catalog.operations.map { it.name }
        assertEquals(emptyList(), names.groupBy { it }.filterValues { it.size > 1 }.keys.toList())
    }

    test("every operation declares a capability and an error type") {
        Catalog.operations.forEach {
            assertTrue(it.capabilities.isNotEmpty(), "${it.name} declares no capability")
            assertTrue(it.errors.name.isNotBlank() && it.errors.descriptor.codes.isNotEmpty(), "${it.name} declares no error codes")
            assertTrue(it.since in 1..ProtocolVersion.Current, "${it.name} since ${it.since}")
        }
    }

    test("commands declare retry semantics and queries don't") {
        Catalog.descriptors.forEach {
            when (it.kind) {
                OperationKind.Command -> assertTrue(it.retry != null, "${it.name} has no retry semantics")
                else -> assertEquals(null, it.retry, it.name)
            }
        }
    }

    test("families list their operations in declaration order") {
        assertEquals(
            listOf("knowledge.search", "knowledge.get", "knowledge.changes", "knowledge.undo", "knowledge.settings", "knowledge.saveSettings", "knowledge.test"),
            KnowledgeOperations.operations.map { it.name },
        )
        assertTrue(KnowledgeOperations.operations.all { it in Catalog.operations })
    }

    test("a declared error carries a code of its type") {
        assertEquals(WireErrorCode.NotFound, KnowledgeError.NoteNotFound("x").code)
        assertTrue(KnowledgeError.NoteNotFound("x").code in KnowledgeError.descriptor.codes)
    }

    test("descriptors are data") {
        val serializer = ListSerializer(OperationDescriptor.serializer())
        val json = ProtocolJson.encodeToString(serializer, Catalog.descriptors)
        assertEquals(Catalog.descriptors, ProtocolJson.decodeFromString(serializer, json))
        val undo = Catalog.descriptors.single { it.name == "knowledge.undo" }
        assertEquals(OperationDescriptor("knowledge.undo", OperationKind.Command, setOf(Capability.Management), ErrorTypeDescriptor("knowledge", setOf(WireErrorCode.NotFound)), 9, retry = Retry.Idempotent), undo)
    }
}
