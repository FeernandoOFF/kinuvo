package kinuvo.server.plugins

import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.service.ServiceKind
import kinuvo.server.plugin.ConfigurableProvider
import kinuvo.server.plugin.Notifier
import kinuvo.server.plugin.PluginAccessDenied
import kinuvo.server.plugin.PluginGrants
import kinuvo.server.plugin.PluginHost
import kinuvo.server.plugin.PluginHosts
import kinuvo.server.plugin.SearchRegion
import kinuvo.server.plugin.WebSearch
import kinuvo.server.plugin.format2.*
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

private val log = KotlinLogging.logger("kinuvo.plugins")

/** The in-process tier (ADR 0054): first-party Kotlin format-2 plugins, sent envelopes unencoded. */
@OptIn(ExperimentalAtomicApi::class)
class InProcessPlugins(val plugins: List<Plugin> = emptyList()) {
    private val ids = AtomicLong(0)

    init {
        plugins.forEach { it.manifest.check() }
        val instances = plugins.map { it.instance }
        require(instances.distinct().size == instances.size) { "Duplicate plugin instances" }
    }

    val instances get() = plugins.map { it.instance }

    /** Every [kind] service the plugins contribute. */
    fun services(kind: ServiceKind): List<ServiceContribution> = plugins.flatMap { plugin ->
        plugin.manifest.contributions.filterIsInstance<Contribution.Service>().filter { it.kind == kind }.map { ServiceContribution(this, plugin, it) }
    }.also { services -> require(services.map { it.id }.distinct().size == services.size) { "Duplicate service provider IDs" } }

    suspend fun activate() = plugins.forEach { send(it, Envelope.LIFECYCLE, Activate) }

    suspend fun release(agentId: AgentId) {
        var failure: Throwable? = null
        plugins.forEach { plugin ->
            try { send(plugin, Envelope.LIFECYCLE, Release(agentId)) } catch (e: Throwable) { if (failure == null) failure = e else failure.addSuppressed(e) }
        }
        failure?.let { throw it }
    }

    /** Sends every plugin [Shutdown], even after one fails or is cancelled; a cancellation is rethrown once all have been sent. */
    suspend fun shutdown() {
        var cancelled: CancellationException? = null
        plugins.forEach { plugin ->
            try { send(plugin, Envelope.LIFECYCLE, Shutdown) } catch (e: CancellationException) {
                if (cancelled == null) cancelled = e else cancelled.addSuppressed(e)
            } catch (e: Exception) { log.warn(e) { "${plugin.instance} failed to shut down" } }
        }
        cancelled?.let { throw it }
    }

    /** Sends [payload] to [plugin]'s [target] and returns its result; [call] holds the ports the invocation may use. */
    suspend fun send(plugin: Plugin, target: String, payload: Message, call: Call = ports(plugin, null, PluginGrants(plugin.instance))): Message {
        val id = ids.incrementAndFetch()
        val answer = plugin.handle(Envelope(id, Envelope.Kind.Call, target, payload), call)
        check(answer.id == id && answer.target == target) { "${plugin.instance} answered another message" }
        return when (answer.kind) {
            Envelope.Kind.Result -> answer.payload
            Envelope.Kind.Failure -> error((answer.payload as? Failure)?.message ?: "${plugin.instance} failed")
            Envelope.Kind.Call -> error("${plugin.instance} answered with a call")
        }
    }

    /** The ports of one invocation of [plugin]: what [grants] bind, reached through [host]. Refusals are logged. */
    fun ports(plugin: Plugin, host: PluginHost?, grants: PluginGrants): Call = Call { message ->
        val access = plugin.manifest.access
        fun refuse(resource: String) = message.failure(Refused(resource)).also { log.warn { "Refused ${plugin.instance} $resource" } }
        try {
            when (val payload = message.payload) {
                is HttpCall -> if (host == null || payload.request.network !in grants.network) refuse("network ${payload.request.network}")
                    else message.result(HttpResult(host.http(payload.request)))
                is SecretCall -> when {
                    payload.name !in access.secrets -> refuse("secret ${payload.name}")
                    payload.name !in grants.secrets || host == null -> message.result(SecretValue(null))
                    else -> message.result(SecretValue(host.secret(payload.name)))
                }
                else -> refuse(message.target)
            }
        } catch (_: PluginAccessDenied) {
            refuse(message.target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message.failure(Failed(e.message ?: e::class.simpleName ?: "Failed"))
        }
    }
}

val Plugin.instance get() = PluginInstanceId(manifest.plugin.id)

/** A service a format-2 plugin contributes, configured like the Server's other providers. */
class ServiceContribution internal constructor(private val tier: InProcessPlugins, val plugin: Plugin, val service: Contribution.Service) : ConfigurableProvider {
    override val id get() = service.id
    override val name get() = service.name
    override val settings get() = plugin.manifest.settings
    override val hostAccess get() = plugin.manifest.access
    val instance get() = plugin.instance

    fun webSearch(options: Map<String, String>, hosts: PluginHosts): WebSearch = object : WebSearch {
        private val send = sender(options, hosts)
        override suspend fun search(query: String, limit: Int, news: Boolean, region: SearchRegion?) =
            (send { Search(query, limit, news, region, it) } as SearchResults).results
        override suspend fun read(url: String) = (send { ReadPage(url, it) } as Page).markdown
    }

    fun notifier(options: Map<String, String>, hosts: PluginHosts): Notifier {
        val send = sender(options, hosts)
        return Notifier { notification -> send { Notify(notification, it) } }
    }

    /** Sends to the service with [options]: what they bind as grants, the rest as plain settings. */
    private fun sender(options: Map<String, String>, hosts: PluginHosts): suspend ((Map<String, String>) -> Message) -> Message {
        val grants = grants(instance, options)
        val call = tier.ports(plugin, hosts.bind(hostAccess, instance) { grants }, grants)
        val plain = effectiveOptions(options) - hostAccess.network - hostAccess.secrets
        return { payload -> tier.send(plugin, service.target, payload(plain), call) }
    }
}
