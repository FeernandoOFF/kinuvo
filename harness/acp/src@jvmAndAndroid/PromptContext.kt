package kinuvo.harness.acp

import com.agentclientprotocol.rpc.RequestId
import kinuvo.harness.RunKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Which [RunKind] a permission request may be judged by: only that of the one outgoing prompt still awaiting its response. */
class PromptContext {
    private sealed interface State { val generation: Long }
    private data class Unknown(override val generation: Long) : State
    private data class Preparing(override val generation: Long, val kind: RunKind) : State
    private data class Known(override val generation: Long, val kind: RunKind, val request: RequestId) : State

    private val state = MutableStateFlow<State>(Unknown(0))

    val kind: RunKind? get() = (state.value as? Known)?.kind
    val generation: Long get() = state.value.generation

    fun dispatch(kind: RunKind) = state.update { Preparing(it.generation + 1, kind) }

    fun sent(id: RequestId) = state.update { if (it is Preparing) Known(it.generation, it.kind, id) else Unknown(it.generation + 1) }

    fun settled(id: RequestId) = state.update { if (it is Known && it.request == id) Unknown(it.generation + 1) else it }

    fun cancelled() = state.update { Unknown(it.generation + 1) }
}
