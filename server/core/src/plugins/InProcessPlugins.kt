package kinuvo.server.plugins

import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.plugin.PluginAccess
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
class InProcessPlugins(val plugins: List<Plugin> = emptyList(), val policy: PluginPolicy = PluginPolicy.Unrestricted) {
    private val ids = AtomicLong(0)

    init {
        plugins.forEach { it.manifest.check() }
        val instances = plugins.map { it.instance }
        require(instances.distinct().size == instances.size) { "Duplicate plugin instances" }
    }

    val instances get() = plugins.map { it.instance }

    fun plugin(pluginId: String) = plugins.firstOrNull { it.manifest.plugin.id == pluginId }

    /** Every [kind] service the plugins contribute, once per instance [instances] names for each plugin. */
    fun services(kind: ServiceKind, instances: (Plugin) -> List<PluginInstanceId> = { listOf(it.instance) }): List<ServiceContribution> =
        contributions(kind, instances).also { services -> require(services.map { it.id }.distinct().size == services.size) { "Duplicate service provider IDs" } }

    /** A provider ID that the services of [instances] would give twice within one kind. */
    fun serviceCollision(instances: (Plugin) -> List<PluginInstanceId>): String? = ServiceKind.entries.firstNotNullOfOrNull { kind ->
        contributions(kind, instances).map { it.id }.groupBy { it }.filterValues { it.size > 1 }.keys.firstOrNull()
    }

    private fun contributions(kind: ServiceKind, instances: (Plugin) -> List<PluginInstanceId>) = plugins.flatMap { plugin ->
        plugin.manifest.contributions.filterIsInstance<Contribution.Service>().filter { it.kind == kind }.flatMap { service ->
            instances(plugin).map { ServiceContribution(this, plugin, service, it) }
        }
    }

    /** What [instance] of [plugin] may reach once an admin [approved] access: requested ∩ approved ∩ [policy]. */
    fun allowed(plugin: Plugin, instance: PluginInstanceId, approved: PluginAccess) = effectiveAccess(instance, plugin.manifest.access, approved, policy)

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
    suspend fun send(plugin: Plugin, target: String, payload: Message, call: Call = ports(plugin, null) { PortAccess(PluginAccess(), PluginGrants(plugin.instance)) }): Message {
        val id = ids.incrementAndFetch()
        val answer = plugin.handle(Envelope(id, Envelope.Kind.Call, target, payload), call)
        check(answer.id == id && answer.target == target) { "${plugin.instance} answered another message" }
        return when (answer.kind) {
            Envelope.Kind.Result -> answer.payload
            Envelope.Kind.Failure -> error((answer.payload as? Failure)?.message ?: "${plugin.instance} failed")
            Envelope.Kind.Call -> error("${plugin.instance} answered with a call")
        }
    }

    /**
     * The ports of one invocation of [plugin], reached through [host]. [access] is read on every port call, and [host]
     * reads its grants again after resolving references, so a revoked approval refuses calls already under way.
     * A resource outside the effective access is refused, and refusals are logged.
     */
    fun ports(plugin: Plugin, host: PluginHost?, access: () -> PortAccess): Call = Call { message ->
        val (allowed, grants) = access()
        val payload = message.payload
        val resource = when (payload) {
            is HttpCall -> "network ${payload.request.network}"
            is SecretCall -> "secret ${payload.name}"
            else -> message.target
        }
        fun refuse() = message.failure(Refused(resource)).also { log.warn { "Refused ${grants.instance.pluginId}/${grants.instance.instanceId} $resource" } }
        try {
            when (payload) {
                is HttpCall -> if (host == null || payload.request.network !in allowed.network || payload.request.network !in grants.network) refuse()
                    else message.result(HttpResult(host.http(payload.request)))
                is SecretCall -> when {
                    payload.name !in allowed.secrets -> refuse()
                    payload.name !in grants.secrets || host == null -> message.result(SecretValue(null))
                    else -> message.result(SecretValue(host.secret(payload.name)))
                }
                else -> refuse()
            }
        } catch (_: PluginAccessDenied) {
            refuse()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message.failure(Failed(e.message ?: e::class.simpleName ?: "Failed"))
        }
    }
}

val Plugin.instance get() = PluginInstanceId(manifest.plugin.id)

/** What a port call may reach: the effective access, and what the installation's settings bind within it. */
data class PortAccess(val allowed: PluginAccess, val grants: PluginGrants)

/** A service one installation instance of a format-2 plugin contributes, configured like the Server's other providers. */
class ServiceContribution internal constructor(private val tier: InProcessPlugins, val plugin: Plugin, val service: Contribution.Service, val instance: PluginInstanceId) : ConfigurableProvider {
    private val default get() = instance.instanceId == PluginInstanceId(instance.pluginId).instanceId
    override val id get() = if (default) service.id else "${service.id}/${instance.instanceId}"
    override val name get() = if (default) service.name else "${service.name} (${instance.instanceId})"
    override val settings get() = plugin.manifest.settings
    override val hostAccess get() = plugin.manifest.access

    /** A search through this service with [options]; [approved] is read on every call, so a changed approval applies at once. */
    fun webSearch(options: Map<String, String>, hosts: PluginHosts, approved: () -> PluginAccess): WebSearch = object : WebSearch {
        private val send = sender(options, hosts, approved)
        override suspend fun search(query: String, limit: Int, news: Boolean, region: SearchRegion?) =
            (send { Search(query, limit, news, region, it) } as SearchResults).results
        override suspend fun read(url: String) = (send { ReadPage(url, it) } as Page).markdown
    }

    fun notifier(options: Map<String, String>, hosts: PluginHosts, approved: () -> PluginAccess): Notifier {
        val send = sender(options, hosts, approved)
        return Notifier { notification -> send { Notify(notification, it) } }
    }

    /** Sends to the service with [options]: what they bind as grants within the effective access, the rest as plain settings. */
    private fun sender(options: Map<String, String>, hosts: PluginHosts, approved: () -> PluginAccess): suspend ((Map<String, String>) -> Message) -> Message {
        val plain = effectiveOptions(options) - hostAccess.network - hostAccess.secrets
        val access = {
            val allowed = tier.allowed(plugin, instance, approved())
            PortAccess(allowed, grants(instance, options).within(allowed))
        }
        val call = tier.ports(plugin, hosts.bind(hostAccess, instance) { access().grants }, access)
        return { payload -> tier.send(plugin, service.target, payload(plain), call) }
    }
}
