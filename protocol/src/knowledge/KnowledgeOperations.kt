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
    data class ChangeNotFound(val id: String) : KnowledgeError(WireErrorCode.NotFound, "No change '$id'")
    /** The change was made in another provider or space than Knowledge uses now. */
    data object Moved : KnowledgeError(WireErrorCode.Conflict, "Switch Knowledge back to where this change was made before undoing it")
    /** Settings that can't be saved, with [reason] worded for the user. */
    data class InvalidSettings(val reason: String) : KnowledgeError(WireErrorCode.InvalidParams, reason)
    /** A title or schema name that matches several; [reason] says what to use instead. */
    data class Ambiguous(val reason: String) : KnowledgeError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<KnowledgeError>(KnowledgeError::class, "knowledge", WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams)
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
    /** An Agent changed Knowledge, or a change was undone. */
    val KnowledgeChanged = event("knowledge.changed", KnowledgeChange.serializer(), Device)
}
