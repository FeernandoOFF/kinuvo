package kinuvo.server

import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.Interrupt
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionUpdate
import kinuvo.protocol.session.forLegacyClient
import kinuvo.protocol.tool.ToolNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * This update as a caller sees it: without [management], an Agent wait's preview body is withheld; without [tolerantEntries], entry
 * types an older client doesn't know are rewritten for it.
 */
internal fun SessionUpdate.forCaller(management: Boolean, tolerantEntries: Boolean): SessionUpdate {
    fun approval(interaction: PendingInteraction): PendingInteraction {
        if (interaction !is PendingInteraction.Approval || interaction.toolCallName != ToolNames.AGENTS_WAIT) return interaction
        val preview = interaction.preview ?: return interaction
        return if (preview.body == null || management) interaction else interaction.copy(preview = preview.copy(body = null))
    }

    fun interrupt(interrupt: Interrupt): Interrupt {
        val metadata = interrupt.metadata ?: return interrupt
        val extra = metadata["kinuvo"] as? JsonObject ?: return interrupt
        if (management || extra["toolCallName"]?.jsonPrimitive?.contentOrNull != ToolNames.AGENTS_WAIT) return interrupt
        val preview = extra["preview"] as? JsonObject ?: return interrupt
        if ("body" !in preview) return interrupt
        return interrupt.copy(metadata = JsonObject(metadata + ("kinuvo" to JsonObject(extra + ("preview" to JsonObject(preview - "body"))))))
    }

    fun runEvent(event: AgUiEvent): AgUiEvent {
        val outcome = (event as? AgUiEvent.RunFinished)?.outcome as? RunOutcome.Interrupted
        return if (event is AgUiEvent.RunFinished && outcome != null) event.copy(outcome = RunOutcome.Interrupted(outcome.interrupts.map(::interrupt))) else event
    }

    val change = when (val change = if (tolerantEntries) change else change.forLegacyClient()) {
        is SessionChange.Item -> (change.event as? AgentEvent.InteractionRequested)?.let { change.copy(event = it.copy(interaction = approval(it.interaction))) } ?: change
        is SessionChange.Snapshot -> change.copy(snapshot = change.snapshot.copy(state = change.snapshot.state.copy(pending = change.snapshot.state.pending.map(::approval)), run = change.snapshot.run.map { it.copy(event = runEvent(it.event)) }))
        is SessionChange.Run -> change.copy(event = runEvent(change.event))
        is SessionChange.Continued -> change.copy(run = change.run.map { it.copy(event = runEvent(it.event)) })
        else -> change
    }
    return copy(change = change)
}

private fun SessionChange.forLegacyClient(): SessionChange = when (this) {
    is SessionChange.Entry -> copy(entry = entry.forLegacyClient())
    is SessionChange.Snapshot -> copy(snapshot = snapshot.copy(entries = snapshot.entries.map { it.forLegacyClient() }, state = snapshot.state.copy(entries = snapshot.state.entries.map { it.forLegacyClient() })))
    is SessionChange.Continued -> copy(entries = entries.map { it.forLegacyClient() })
    is SessionChange.Item -> (event as? AgentEvent.ExecutionEntryChanged)?.let { copy(event = it.copy(entry = it.entry.forLegacyClient())) } ?: this
    else -> this
}
