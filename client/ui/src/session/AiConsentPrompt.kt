package kinuvo.ui.session

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import kinuvo.app.settings.HarnessRepository
import kinuvo.app.agent.harnessName
import kinuvo.app.session.HARNESS_CONSENT
import kinuvo.app.session.consentId
import kinuvo.protocol.agent.AgentInfo
import kinuvo.ui.design.ConfirmPopover
import org.koin.compose.koinInject

/** Asks before a message first goes to [id], a third-party model provider or a harness ([consentId]), saying what it receives. */
@Composable
internal fun AiConsentPrompt(visible: Boolean, id: String?, agents: List<AgentInfo>, provider: String? = id?.let(::providerName), onAnswer: (Boolean) -> Unit) {
    if (id?.startsWith(HARNESS_CONSENT) == true) {
        val harnesses by koinInject<HarnessRepository>().state.collectAsState()
        val harness = agents.firstOrNull { consentId(it, "") == id }?.let { harnessName(it, harnesses.connections) } ?: "this Agent’s harness"
        return ConfirmPopover(
            visible, "Send your messages to $harness?",
            "$harness runs on your Server and sends your messages, the files it reads and the results of its tools to the model provider it is signed in to, " +
                "under that provider’s terms and privacy policy. Kinuvo asks once for each harness. See Settings → Privacy policy.",
            "Allow", destructive = false, { onAnswer(false) }, { onAnswer(true) },
        )
    }
    val name = provider ?: "this Agent’s model provider"
    ConfirmPopover(
        visible, "Send your messages to $name?",
        "To reply, the Server sends $name your messages, attachments, the Agent’s Memory and the results of tools it uses, such as Contacts or files. " +
            "$name handles them under its own terms and privacy policy. Kinuvo asks once for each provider; Apple’s models need no permission. " +
            "See Settings → Privacy policy.",
        "Allow", destructive = false, { onAnswer(false) }, { onAnswer(true) },
    )
}

/** Names for providers when the Server's model catalog hasn't loaded. */
internal fun providerName(id: String): String? = when (id) {
    "" -> null
    "codex" -> "OpenAI (ChatGPT)"
    "openai" -> "OpenAI"
    "anthropic" -> "Anthropic"
    else -> id
}
