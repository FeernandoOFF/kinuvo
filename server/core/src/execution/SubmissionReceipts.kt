package kinuvo.server.execution

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SendResult
import kinuvo.protocol.session.SessionId
import kinuvo.server.plugin.sha256
import kinuvo.server.storage.SUBMISSION_RECEIPT_LIMIT
import kinuvo.server.storage.SUBMISSION_RECEIPT_RETENTION_MILLIS
import kinuvo.server.storage.SubmissionReceipt
import kinuvo.server.storage.SubmissionConsumption
import kinuvo.server.storage.SubmissionReceiptStore
import kinuvo.server.storage.KinuvoDatabase
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Called under the runner's admission lock; only hashes and admission outcomes are retained. */
internal class SubmissionReceipts(private val store: SubmissionReceiptStore?, private val clock: () -> Long) {
    private val lock = Mutex()
    private val memory = linkedMapOf<Pair<String, String>, SubmissionReceipt>()

    private fun canonical(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.keys.sorted().associateWith { canonical(value.getValue(it)) })
        is JsonArray -> JsonArray(value.map(::canonical))
        else -> value
    }

    private fun hash(params: SendParams) = sha256(canonical(ProtocolJson.encodeToJsonElement(SendParams.serializer(), params)).toString().encodeToByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    suspend fun get(params: SendParams): SubmissionReceipt? {
        val session = params.sessionId?.value ?: return null
        val id = params.submissionId ?: return null
        return if (store != null) store.get(session, id, clock()) else lock.withLock {
            memory.entries.removeAll { it.value.writtenAt <= clock() - SUBMISSION_RECEIPT_RETENTION_MILLIS }
            memory[session to id]
        }
    }

    fun matches(receipt: SubmissionReceipt, params: SendParams) = receipt.inputHash == hash(params)

    fun result(receipt: SubmissionReceipt, params: SendParams) = SendResult(SessionId(receipt.sessionId), RunId(receipt.runId), params.text, queued = receipt.queued)

    suspend fun put(params: SendParams, result: SendResult) {
        val id = params.submissionId ?: return
        val receipt = SubmissionReceipt(sessionId = result.sessionId.value, submissionId = id,
            inputHash = hash(params.copy(sessionId = result.sessionId)), runId = result.runId.value, queued = result.queued, writtenAt = clock())
        if (store != null) store.put(receipt) else lock.withLock {
            memory.entries.removeAll { it.value.writtenAt <= clock() - SUBMISSION_RECEIPT_RETENTION_MILLIS }
            memory[receipt.sessionId to id] = receipt
            memory.keys.filter { it.first == receipt.sessionId }.dropLast(SUBMISSION_RECEIPT_LIMIT).forEach(memory::remove)
        }
    }

    internal var admissionWritten: suspend () -> Unit = {}

    suspend fun admit(database: KinuvoDatabase?, params: SendParams, result: SendResult, write: suspend () -> Unit) {
        if (params.submissionId == null) return write()
        suspend fun commit() {
            write()
            admissionWritten()
            put(params, result)
        }
        withContext(NonCancellable) {
            if (database != null) database.transaction { commit() } else commit()
        }
    }

    internal var settlementWritten: suspend () -> Unit = {}

    suspend fun settle(database: KinuvoDatabase?, session: SessionId, queuedId: String, consumption: SubmissionConsumption?, write: suspend () -> Unit) {
        withContext(NonCancellable) {
            suspend fun commit() {
                write()
                store?.settle(session.value, queuedId, consumption)
                settlementWritten()
            }
            if (database != null) database.transaction { commit() } else commit()
            if (store == null) lock.withLock {
                memory.entries.filter { it.value.sessionId == session.value && it.value.runId == queuedId && it.value.queued }
                    .forEach { it.setValue(it.value.copy(consumption = consumption)) }
            }
        }
    }

    suspend fun delete(session: SessionId) {
        store?.delete(session.value)
        lock.withLock { memory.keys.removeAll { it.first == session.value } }
    }
}
