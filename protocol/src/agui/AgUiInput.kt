package kinuvo.protocol.agui

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** The part of AG-UI 1.0's `RunAgentInput` a Kinuvo run reads; history, client tools, context and state are ignored (ADR 0053). */
@Serializable
data class RunAgentInput(
    val threadId: String,
    val runId: String,
    val messages: List<JsonObject> = emptyList(),
    val resume: List<ResumeEntry> = emptyList(),
    val protocolVersion: String? = null,
)

/** An answer to one interrupt that ended an earlier run. */
@Serializable
data class ResumeEntry(val interruptId: String, val status: ResumeStatus, val payload: JsonElement? = null, val metadata: JsonObject? = null)

@Serializable
enum class ResumeStatus {
    @SerialName("resolved") Resolved,
    @SerialName("cancelled") Cancelled,
}
