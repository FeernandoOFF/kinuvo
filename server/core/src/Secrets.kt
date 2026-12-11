package kinuvo.server

import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.protocol.secret.SecretEntry
import kinuvo.protocol.secret.SecretError
import kinuvo.protocol.secret.SecretProviderStatus
import kinuvo.protocol.secret.SecretRefusal
import kinuvo.server.plugin.SecretProviderRefused
import kinuvo.server.plugin.SecretProvider
import kinuvo.server.plugin.SecretResolver
import kinuvo.server.plugin.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kinuvo.server.plugin.ToolRun

/**
 * Expands `${VAR}`s and Secret references in config. Resolved secrets stay in memory for [ttl] (dropped at the next use
 * after that) and are never written or sent to clients; errors name the reference, not the value.
 */
class Secrets(val providers: List<SecretProvider> = emptyList(), private val ttl: Duration = 5.minutes, private val time: TimeSource = TimeSource.Monotonic) : SecretResolver {
    private val lock = Mutex()
    private val cache = mutableMapOf<String, Pair<String, TimeMark>>()
    /** Bumped by [refresh], so a read that started before it isn't cached after it. */
    private var generation = 0

    override suspend fun resolve(uri: String, reason: String): String {
        val started = lock.withLock {
            expire()
            cache[uri]?.let { return it.first }
            generation
        }
        val provider = find(uri.substringBefore("://")) ?: throw IllegalStateException("Can't read $uri: No secret provider for ${uri.substringBefore("://")}:// references")
        val value = try {
            provider.resolve(uri, reason)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecretProviderRefused) {
            throw IllegalStateException("Can't read $uri: ${e.refusal.text}")
        } catch (e: Exception) {
            throw IllegalStateException("Can't read $uri: the ${provider.name} provider failed (${e::class.simpleName})")
        }
        lock.withLock { if (generation == started) cache[uri] = value to time.markNow() }
        return value
    }

    /** Forgets resolved values, so the next use reads them again. */
    suspend fun refresh() = lock.withLock {
        cache.clear()
        generation++
    }

    /** [tool] with the secrets still in memory masked in what it returns or fails with. */
    fun redacting(tool: Tool): Tool = object : Tool by tool {
        override suspend fun execute(args: JsonObject) = redacted { tool.execute(args) }
        override suspend fun execute(args: JsonObject, callId: String) = redacted { tool.execute(args, callId) }
        override suspend fun execute(args: JsonObject, callId: String, run: ToolRun) = redacted { tool.execute(args, callId, reporting(run)) }
        override suspend fun executeResult(args: JsonObject, callId: String, run: ToolRun) = failing { tool.executeResult(args, callId, reporting(run)) }.let {
            it.copy(output = redact(it.output), appResult = it.appResult?.let { value -> redact(value) as JsonObject })
        }
        private fun reporting(run: ToolRun) = object : ToolRun by run {
            override suspend fun progress(content: String) = run.progress(redact(content))
            override fun background(started: String, work: suspend () -> String) = run.background(started) { redacted(work) }
        }
        private suspend fun redacted(block: suspend () -> String) = redact(failing(block))
        private suspend fun <T> failing(block: suspend () -> T) = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException(redact(e.message ?: e.toString()))
        }
    }

    /** [value] with the secrets masked in its keys and strings, which JSON escaping would hide from [redact]. */
    private suspend fun redact(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.entries.associate { (k, v) -> redact(k) to redact(v) })
        is JsonArray -> JsonArray(value.map { redact(it) })
        is JsonPrimitive -> if (value.isString) JsonPrimitive(redact(value.content)) else value
    }

    /** [text] with the secrets still in memory masked, e.g. in a tool's output. */
    override suspend fun redact(text: String): String = lock.withLock { expire(); cache.values.map { it.first } }
        .filter { it.length >= MIN_REDACTED }.sortedByDescending { it.length }
        .fold(text) { t, secret -> t.replace(secret, MASK) }

    private fun expire() = cache.values.removeAll { it.second.elapsedNow() >= ttl }

    context(_: Raise<SecretError>)
    fun provider(scheme: String): SecretProvider = find(scheme) ?: raise(SecretError.UnknownProvider(scheme))

    /** Every provider's status, with nothing a failure printed. */
    suspend fun statuses(): List<SecretProviderStatus> = providers.map { statusOf(it) }

    context(_: Raise<SecretError>)
    suspend fun connect(scheme: String, token: String): SecretProviderStatus = provider(scheme).let { provider ->
        refusing(provider) { provider.connect(token) }
        refresh()
        statusOf(provider)
    }

    context(_: Raise<SecretError>)
    suspend fun disconnect(scheme: String): SecretProviderStatus = provider(scheme).let { provider ->
        refusing(provider) { provider.disconnect() }
        refresh()
        statusOf(provider)
    }

    context(_: Raise<SecretError>)
    suspend fun browse(scheme: String, path: List<String>): List<SecretEntry> = provider(scheme).let { provider -> refusing(provider) { provider.browse(path) } }

    private suspend fun statusOf(provider: SecretProvider): SecretProviderStatus = try {
        provider.status()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        SecretProviderStatus(provider.scheme, provider.name, detail = SecretRefusal.CheckFailed.text)
    }

    /**
     * [block]'s result, or the provider's refusal as a declared error. Any other failure is rethrown without its message
     * or cause, which can hold what a CLI printed, so neither the wire nor a log can carry a token from it.
     */
    context(_: Raise<SecretError>)
    private suspend fun <T> refusing(provider: SecretProvider, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: SecretProviderRefused) {
        raise(if (e.refusal == SecretRefusal.TokenRejected) SecretError.TokenRejected else SecretError.Unavailable(e.refusal))
    } catch (e: SerializationException) {
        throw SecretProviderFailed(provider, e)
    } catch (e: IllegalArgumentException) {
        throw e
    } catch (e: Exception) {
        throw SecretProviderFailed(provider, e)
    }

    private fun find(scheme: String) = providers.firstOrNull { it.scheme == scheme }

    companion object {
        private const val MASK = "••••"
        private const val MIN_REDACTED = 4
    }
}

/** A provider failed in a way that has no declared error; it names the failure's type, never its message or cause. */
class SecretProviderFailed(provider: SecretProvider, failure: Throwable) : IllegalStateException("The ${provider.name} provider failed (${failure::class.simpleName})")
