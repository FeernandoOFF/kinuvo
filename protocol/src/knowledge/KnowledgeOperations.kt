package kinuvo.protocol.knowledge

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

sealed class KnowledgeError(override val code: String, override val message: String) : OperationError {
    data class NoteNotFound(val ref: String) : KnowledgeError(WireErrorCode.NotFound, "No note '$ref'")

    companion object : ErrorType<KnowledgeError>("knowledge", WireErrorCode.NotFound)
}

object KnowledgeOperations : OperationFamily<KnowledgeError>(KnowledgeError, since = 9) {
    val Search = query("knowledge.search", KnowledgeSearchParams.serializer(), ListSerializer(NoteSummary.serializer()), Device)
    /** A note by ref or title. */
    val GetNote = query("knowledge.get", NoteRef.serializer(), Note.serializer(), Device)
    /** The latest changes Agents made, newest first. */
    val Changes = query("knowledge.changes", KnowledgeChangesParams.serializer(), ListSerializer(KnowledgeChange.serializer()), Device)
    val Undo = command("knowledge.undo", KnowledgeChangeRef.serializer(), KnowledgeChange.serializer(), Retry.Idempotent, Management)
    val Settings = query("knowledge.settings", Unit.serializer(), KnowledgeSetup.serializer(), Management)
    val SaveSettings = command("knowledge.saveSettings", KnowledgeSettings.serializer(), KnowledgeSetup.serializer(), Retry.Idempotent, Management)
    /** Reads the schema with unsaved settings, so a broken setup shows in Settings rather than to Agents. */
    val Test = query("knowledge.test", KnowledgeSettings.serializer(), KnowledgeTestResult.serializer(), Management)
}
