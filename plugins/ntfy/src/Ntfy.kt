package kinuvo.plugins.ntfy

import kinuvo.server.plugin.Notification
import kinuvo.server.plugin.format2.*
import kinuvo.protocol.device.*
import kinuvo.protocol.plugin.*
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.settings.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

class NtfyPlugin : Plugin {
    override val manifest = Manifest(
        PluginDefinition("kinuvo.ntfy", "ntfy"),
        listOf(Contribution.Service(ServiceKind.Notifications, "ntfy")),
        SettingsSchema(listOf(
            SettingsField("topic", "Topic", description = "Install the ntfy app on your phone and subscribe to this topic. Anyone who knows the topic can read it on a public server, so make it long and random.",
                placeholder = "kinuvo-…", required = true, randomPrefix = "kinuvo-", link = SettingsFieldLink("url")),
            SettingsField("url", "Server URL", SettingsFieldType.Url, "Only for a self-hosted ntfy.", defaultValue = Ntfy.DEFAULT_URL),
            SettingsField("token", "Access token", description = "Only for protected topics.", placeholder = "tk_…", sensitive = true),
        )),
        PluginAccess(network = setOf("url"), secrets = setOf("topic", "token")),
    )

    override suspend fun handle(message: Envelope, call: Call) = message.answer { payload ->
        when (payload) {
            is Lifecycle -> Done
            is Notify -> { Ntfy(Ports(call)).send(payload.notification); Done }
            else -> error("ntfy can't handle ${payload::class.simpleName}")
        }
    }
}

/** Publishes using the host-bound server, topic and optional access token. */
class Ntfy(private val ports: Ports) {
    suspend fun send(notification: Notification) {
        val headers = mutableMapOf("Content-Type" to "application/json")
        ports.secret(TOKEN)?.let { headers["Authorization"] = "Bearer $it" }
        val body = buildJsonObject {
            put("topic", checkNotNull(ports.secret(TOPIC)) { "Set a topic" })
            put("title", notification.title)
            put("message", notification.body.ifBlank { notification.title })
            put("priority", if (notification.urgent) 4 else 3)
            notification.agentId?.let { agent ->
                val link = Links.chat(agent, notification.sessionId)
                put("click", link)
                putJsonArray("actions") { addJsonObject { put("action", "view"); put("label", "Open in Kinuvo"); put("url", link) } }
            }
        }.toString()
        val res = ports.http(PluginHttpRequest(URL, method = "POST", headers = headers, body = body))
        check(res.status in 200..299) { "ntfy failed (HTTP ${res.status}): ${res.body.take(300)}" }
    }

    companion object {
        const val DEFAULT_URL = "https://ntfy.sh"
        private const val TOPIC = "topic"
        private const val URL = "url"
        private const val TOKEN = "token"
    }
}
