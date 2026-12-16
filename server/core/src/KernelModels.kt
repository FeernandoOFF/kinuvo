package kinuvo.server

import arrow.core.raise.Raise
import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.harness.FinishReason
import kinuvo.harness.ModelChoice
import kinuvo.harness.ModelError
import kinuvo.harness.ModelEvent
import kinuvo.harness.ModelPurpose
import kinuvo.harness.ModelRequest
import kinuvo.harness.ModelUsage
import kinuvo.harness.ModelUse
import kinuvo.harness.Models
import kinuvo.harness.complete
import kinuvo.harness.with
import kinuvo.protocol.agent.AgentError
import kinuvo.protocol.capability.CapabilityState
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionSettings
import kinuvo.protocol.usage.RequestKind
import kinuvo.protocol.usage.RequestMetrics
import kotlinx.coroutines.CancellationException
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger("kinuvo.models")

/** The kernel's [Models]; [onUsage] gets each one-shot request's metrics with the use they are attributed to. */
internal class KernelModels(
    private val harness: AgentRuntime,
    private val composer: RunComposer,
    private val unmanagedModels: Boolean,
    private val onUsage: suspend (ModelUse, RequestMetrics) -> Unit = { use, metrics ->
        logger.info { "${use.purpose} request of ${use.agent.value}${use.sessionId?.let { " in ${it.value}" }.orEmpty()}: ${metrics.provider}/${metrics.model}, ${metrics.inputTokens} in, ${metrics.outputTokens} out" }
    },
) : Models {
    override suspend fun choose(use: ModelUse): ModelChoice {
        val agent = harness.store.agents().firstOrNull { it.id == use.agent } ?: throw ServerException(AgentError.NotFound(use.agent))
        // A Session that can't be read might be Hidden, so its content goes nowhere.
        val session = use.sessionId?.let { harness.store.session(agent.id, it) }
        val own = composer.effective(session?.let { agent.with(it.settings) } ?: agent, null)
        val explicit = use.model
        if (session?.hidden == true) {
            check(explicit == null || explicit.provider == own.agent.config.provider && explicit.model == own.agent.config.model) { "A Hidden Session's content goes only to the model it pinned" }
            return choice(own)
        }
        if (explicit != null) return choice(composer.effective(agent, null, SessionSettings(model = explicit.model, provider = explicit.provider)).also { requireReady(it) })
        utility(use.purpose, own)?.let { return it }
        // A Reflection reports its failures in its result, so the Agent's own model isn't checked up front.
        if (use.purpose != ModelPurpose.Reflection) requireReady(own)
        return choice(own)
    }

    context(raise: Raise<ModelError>)
    override suspend fun complete(use: ModelUse, instructions: String, history: List<SessionEntry>, choice: ModelChoice?): String {
        val choice = choice ?: choose(use)
        val config = choice.agent.config
        val at = harness.sources.clock.now().toEpochMilliseconds()
        val start = TimeSource.Monotonic.markNow()
        var first: Long? = null
        var usage: ModelUsage? = null
        var success = false
        try {
            val response = choice.client.complete(ModelRequest(choice.selection.config.model, instructions, history)) { event ->
                if (first == null && (event is ModelEvent.TextDelta || event is ModelEvent.ReasoningDelta)) first = start.elapsedNow().inWholeMilliseconds
                if (event is ModelEvent.Finished) usage = event.usage
            }
            if (response.finish == FinishReason.Length) raise.raise(ModelError.Incomplete("The model's response was truncated at its output length limit"))
            success = true
            return response.text
        } finally {
            val kind = if (use.purpose == ModelPurpose.Reflection) RequestKind.Reflection else RequestKind.Chat
            onUsage(use, RequestMetrics(harness.sources.ids.next(), at, kind, config.provider, config.model, config.reasoning,
                start.elapsedNow().inWholeMilliseconds, first, usage?.inputTokens, usage?.outputTokens, success = success))
        }
    }

    /** The owner's utility model for [purpose] when it is usable, else null; only Reflection has one. */
    private suspend fun utility(purpose: ModelPurpose, own: RunComposer.Effective): ModelChoice? {
        if (purpose != ModelPurpose.Reflection) return null
        return try {
            val selected = harness.reflectionModel
            val provider = harness.providers[harness.providerId(selected.provider ?: own.agent.config.provider)]
            val catalog = harness.modelCatalog().providers.firstOrNull { it.id == provider?.id }?.models.orEmpty()
            val info = catalog.firstOrNull { it.id == selected.model && it.tools != false && it.state.actionable }
            if (provider != null && info != null && provider.availability(info.id).actionable) {
                val chosen = own.agent.copy(config = own.agent.config.copy(provider = provider.id, model = info.id))
                choice(RunComposer.Effective(chosen, info, provider, own.profile, own.memoryCap, own.userCap))
            } else null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    private suspend fun requireReady(e: RunComposer.Effective) {
        (if (unmanagedModels) CapabilityState() else e.provider?.availability(e.agent.config.model)
            ?: CapabilityState.unsupported("No model provider '${e.agent.config.provider}'; this model provider is not installed")).requireReady()
    }

    private fun choice(e: RunComposer.Effective): ModelChoice {
        val selection = composer.selection(e)
        return ModelChoice(e.agent, selection, harness.native.modelClient(selection))
    }
}
