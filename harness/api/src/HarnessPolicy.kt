package kinuvo.harness

import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.session.SessionId
import kotlinx.serialization.json.JsonObject

/**
 * A tool call an external harness asks permission for: its shown [title], and whether it [executes] a command, with the
 * [command] line when it could be decoded. An executing call without one can't be checked against the Deny rules.
 * A [native] call, from an adapter that knows the tool, is decided by its identity as well.
 */
data class HarnessToolCall(
    val title: String,
    val command: String? = null,
    val executes: Boolean = command != null,
    val native: HarnessNativeToolCall? = null,
)

/**
 * A call to a tool the adapter identifies by a stable [identity] (never derived from a title), in a [category], with the
 * harness's raw [arguments] and the [path] or [url] it names. An Execute call carries its command in
 * [HarnessToolCall.command]; any other category neither executes nor has one. A call touching several files, such as a
 * patch, lists every one in [paths] and leaves [path] null; the call is decided as a whole, so a refused path refuses it all.
 */
data class HarnessNativeToolCall(
    val identity: ToolIdentity,
    val category: HarnessToolCategory,
    val arguments: JsonObject = JsonObject(emptyMap()),
    val path: String? = null,
    val url: String? = null,
    val paths: List<String> = emptyList(),
)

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
