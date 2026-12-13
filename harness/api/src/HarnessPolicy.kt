package kinuvo.harness

import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.session.SessionId

/** A tool call an external harness asks permission for: its shown [title], and the shell [command] when it runs one. */
data class HarnessToolCall(val title: String, val command: String? = null)

/** The kernel's answer to a [HarnessToolCall]. */
sealed interface HarnessVerdict {
    data object Allow : HarnessVerdict
    data object Ask : HarnessVerdict
    data class Deny(val reason: String) : HarnessVerdict
}

/** The kernel's `Policy` as an external harness reaches it, for the run of [kind] in [session]. */
fun interface HarnessPolicy {
    suspend fun decide(registration: AgentRegistration, session: SessionId, kind: RunKind, call: HarnessToolCall): HarnessVerdict

    companion object {
        /** Asks the user about every call. */
        val Ask = HarnessPolicy { _, _, _, _ -> HarnessVerdict.Ask }
    }
}
