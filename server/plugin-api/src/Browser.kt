package kinuvo.server.plugin

import kinuvo.protocol.browser.*
import kinuvo.protocol.capability.CapabilityState
import kinuvo.protocol.agent.AgentId
/** No tab of this Agent has [tabId], such as one closed since the caller listed them. */
class BrowserTabNotFound(val tabId: String) : IllegalArgumentException("No browser tab for this Agent")

/** Server-owned browsing, separate from paired Computers. Implementations never expose a debugging endpoint. */
interface BrowserService {
    fun availability(): CapabilityState = CapabilityState()
    suspend fun presentation(owner: BrowserOwner): BrowserPresentation = error("Browser window settings unavailable")
    suspend fun presentation(request: BrowserPresentationRequest): BrowserPresentation = error("Browser window settings unavailable")
    suspend fun close() {}
    fun openingGate(owner: BrowserOwner): ScreenGate = error("Screen opening unavailable")
    suspend fun gate(owner: BrowserOwner, tabId: String): ScreenGate = error("Screen control unavailable")
    suspend fun controlChanged(owner: BrowserOwner, tabId: String) {}
    suspend fun userCommand(command: BrowserCommand): BrowserFrame? = error("Screen input unavailable")
    fun screen(owner: BrowserOwner, tabId: String): ScreenSource = error("Live streaming unavailable")
    fun authorize(check: suspend (BrowserOwner) -> Unit) {}
    suspend fun release(agentId: AgentId) {}
    suspend fun deleteAgent(agentId: AgentId) { release(agentId) }
    fun onChange(listener: (BrowserOwner) -> Unit) {}
    suspend fun owners(): List<BrowserOwner> = emptyList()
    suspend fun tabs(owner: BrowserOwner): List<BrowserTab>
    suspend fun command(command: BrowserCommand, user: Boolean = false): BrowserFrame?
}
