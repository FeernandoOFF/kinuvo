package kinuvo.server.plugin.format2

import kinuvo.protocol.plugin.PluginAccess
import kinuvo.protocol.plugin.PluginFileAccess
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.server.plugin.PluginGrants

/** What a host lets an installation reach at most, whatever its manifest requests and an admin approves. */
fun interface PluginPolicy {
    fun limit(instance: PluginInstanceId, requested: PluginAccess): PluginAccess

    companion object {
        val Unrestricted = PluginPolicy { _, requested -> requested }
    }
}

/** The resources both allow; a file root is writable only when both allow writing. */
infix fun PluginAccess.intersect(other: PluginAccess) = PluginAccess(
    network intersect other.network,
    files.filterKeys { it in other.files }.mapValues { (root, access) ->
        if (access == PluginFileAccess.ReadWrite && other.files[root] == PluginFileAccess.ReadWrite) access else PluginFileAccess.Read
    },
    secrets intersect other.secrets,
)

/** Whether every resource of [other] is also in this access, at least as writable. */
operator fun PluginAccess.contains(other: PluginAccess) = (other intersect this) == other

/** An installation's effective access (ADR 0054): what it [requested], an admin [approved] and the host's [policy] allows. */
fun effectiveAccess(instance: PluginInstanceId, requested: PluginAccess, approved: PluginAccess, policy: PluginPolicy) =
    requested intersect approved intersect policy.limit(instance, requested)

/** These grants without bindings outside [access]. */
fun PluginGrants.within(access: PluginAccess) = copy(
    network = network.filterKeys { it in access.network },
    files = files.filterKeys { it in access.files },
    secrets = secrets.filterKeys { it in access.secrets },
)
