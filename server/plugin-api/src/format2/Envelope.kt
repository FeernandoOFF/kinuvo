package kinuvo.server.plugin.format2

import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.plugin.PluginHttpRequest
import kinuvo.protocol.plugin.PluginHttpResponse
import kinuvo.server.plugin.Notification
import kinuvo.server.plugin.SearchRegion
import kinuvo.server.plugin.WebResult
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One message across the plugin boundary, either way: a [Kind.Call] to [target], answered by a result or failure with the same [id]. */
@Serializable
data class Envelope(val id: Long, val kind: Kind, val target: String, val payload: Message) {
    @Serializable
    enum class Kind { Call, Result, Failure }

    fun result(payload: Message) = Envelope(id, Kind.Result, target, payload)
    fun failure(payload: Failure) = Envelope(id, Kind.Failure, target, payload)

    companion object {
        const val LIFECYCLE = "lifecycle"
        const val HTTP = "http"
        const val SECRETS = "secrets"
        fun service(id: String) = "service/$id"
    }
}

/** Payloads, told apart by their `type`. */
@Serializable
sealed interface Message

/** Activation, per-Agent release and shutdown; a plugin answers each with [Done]. */
@Serializable
sealed interface Lifecycle : Message

@Serializable @SerialName("activate")
data object Activate : Lifecycle

@Serializable @SerialName("release")
data class Release(val agentId: AgentId) : Lifecycle

@Serializable @SerialName("shutdown")
data object Shutdown : Lifecycle

@Serializable @SerialName("done")
data object Done : Message

@Serializable
sealed interface Failure : Message {
    val message: String
}

@Serializable @SerialName("failed")
data class Failed(override val message: String) : Failure

/** A port call outside what this invocation was granted. */
@Serializable @SerialName("refused")
data class Refused(val resource: String) : Failure {
    override val message get() = "No access to $resource"
}

/** The allow-listed HTTP port. */
@Serializable @SerialName("http")
data class HttpCall(val request: PluginHttpRequest) : Message

@Serializable @SerialName("httpResult")
data class HttpResult(val response: PluginHttpResponse) : Message

/** The named secrets port. */
@Serializable @SerialName("secret")
data class SecretCall(val name: String) : Message

/** The value bound to a declared secret, null when the installation binds none. */
@Serializable @SerialName("secretValue")
data class SecretValue(val value: String?) : Message

/** Sends [notification] through a notifications service; [settings] are its non-secret settings. */
@Serializable @SerialName("notify")
data class Notify(val notification: Notification, val settings: Map<String, String> = emptyMap()) : Message

@Serializable @SerialName("search")
data class Search(val query: String, val limit: Int, val news: Boolean, val region: SearchRegion? = null, val settings: Map<String, String> = emptyMap()) : Message

@Serializable @SerialName("searchResults")
data class SearchResults(val results: List<WebResult>) : Message

/** Reads a page as Markdown, for `web_fetch`. */
@Serializable @SerialName("readPage")
data class ReadPage(val url: String, val settings: Map<String, String> = emptyMap()) : Message

@Serializable @SerialName("page")
data class Page(val markdown: String?) : Message
