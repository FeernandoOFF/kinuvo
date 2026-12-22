package kinuvo.harness

import kinuvo.protocol.execution.*
import kinuvo.protocol.session.SessionId

/** [output] is the tail of the install command's output. */
data class HarnessInstallResult(val ok: Boolean, val output: String)

interface ExecutionFactory {
    /** A declaration for this exact configuration and mode; omitted categories are unproven. */
    fun gates(config: HarnessConnection, mode: String? = null): HarnessGates = HarnessGates.Unproven
    suspend fun probe(config: HarnessConnection): ExecutionProbe = ExecutionProbe(ExecutionReadiness(true, false, "Probe unavailable", "unsupported"))
    /** The full path of [binary] on the PATH this factory launches commands with; null when absent or when it can't run commands. */
    fun locate(binary: String): String? = null
    /** Runs [argv] (no shell) to completion, keeping the tail of its output; fails once [timeoutMillis] pass. */
    suspend fun install(argv: List<String>, timeoutMillis: Long): HarnessInstallResult = HarnessInstallResult(false, "Installing isn't supported here")
    /** The options [config]'s harness offers a new session started in [cwd], read without a prompt; null when it can't tell. */
    suspend fun discover(config: HarnessConnection, cwd: String): List<HarnessConfigOption>? = null
    /** [sessionId] was deleted and its session is closed: drops whatever this factory keeps for it. */
    suspend fun sessionDeleted(sessionId: SessionId) {}
    /** A session for [binding]. */
    suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession
}
