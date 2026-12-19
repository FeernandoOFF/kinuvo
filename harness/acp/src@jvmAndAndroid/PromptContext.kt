package kinuvo.harness.acp

import com.agentclientprotocol.rpc.RequestId
import kinuvo.harness.RunKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Which [RunKind] a permission request may be judged by: only that of the latest bound prompt, never voice once it was answered. */
class PromptContext {
    private sealed interface State
    private data object Unknown : State
    private class Preparing(val kind: RunKind) : State
    private class Known(val kind: RunKind, val request: RequestId) : State
    /** An accepted prompt's turn can continue past its response (ACP v2), so it keeps its kind without voice auto-allow. */
    private class Accepted(val kind: RunKind) : State

    private val state = MutableStateFlow<State>(Unknown)

    val kind: RunKind? get() = when (val s = state.value) { is Known -> s.kind; is Accepted -> s.kind; else -> null }

    fun dispatch(kind: RunKind) = state.update { Preparing(kind) }

    fun sent(id: RequestId) = state.update { if (it is Preparing) Known(it.kind, id) else Unknown }

    /** A refused prompt leaves no kind; an accepted one keeps its own, without voice. */
    fun settled(id: RequestId, accepted: Boolean) = state.update {
        if (it !is Known || it.request != id) it else if (accepted) Accepted(it.kind.withoutVoice()) else Unknown
    }

    fun cancelled() = state.update { Unknown }

    /** The turn of an accepted prompt ended: what the harness starts next is its own, so it inherits nothing. */
    fun ended() = state.update { if (it is Accepted) Unknown else it }

    private fun RunKind.withoutVoice() = if (this is RunKind.Chat && voice)
        RunKind.Chat(activation, attachments, false, report, catalogs, reports, taskId, discovery) else this
}
