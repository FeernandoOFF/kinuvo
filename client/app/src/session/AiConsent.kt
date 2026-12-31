package kinuvo.app.session

import kinuvo.app.agent.external
import kinuvo.app.connection.Preferences
import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.session.SendDelivery
import kinuvo.protocol.surface.SurfaceAction

/** Asks once per model provider on this Device before Sessions send it messages, attachments and tool results. Apple's own models never need it. */
class AiConsent(private val prefs: Preferences, private val required: Boolean) {
    fun needed(provider: String) = required && provider !in setOf("apple", "local") && prefs["ai-consent.$provider"] == null
    /** Remembers the answer, unless the provider isn't known: the next message asks again. */
    fun grant(provider: String) { if (provider.isNotEmpty()) prefs["ai-consent.$provider"] = "1" }
}

/** What consent is asked for: the harness for an Agent another one runs, as it picks its own provider, else [provider]. */
fun consentId(agent: AgentInfo?, provider: String) = if (agent?.external == true) HARNESS_CONSENT + (agent.connectionId ?: agent.executionKind.name) else provider

const val HARNESS_CONSENT = "harness:"

/** A message held until the user allows [provider], an empty one when the Agent's provider isn't known yet. */
data class AiConsentRequest(val provider: String, val text: String, val voice: Boolean, val action: SurfaceAction? = null, val delivery: SendDelivery = SendDelivery.Turn)
