package kinuvo.server

import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import co.touchlab.stately.collections.ConcurrentMutableMap
import kinuvo.protocol.model.DeviceCode
import kinuvo.protocol.model.ProviderInfo
import kinuvo.protocol.provider.ProviderError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.server.providers.ModelProvider

private val log = KotlinLogging.logger("kinuvo.providers")

/** Model provider sign-ins: each runs in the background after handing its device code to the client; [changed] follows. */
class ProviderLogins(private val providers: List<ModelProvider>, private val scope: CoroutineScope, private val changed: suspend (List<ProviderInfo>) -> Unit) {
    private val running = ConcurrentMutableMap<String, Job>()
    private val errors = ConcurrentMutableMap<String, String>()
    private val lock = Mutex()

    suspend fun list() = providers.map { ProviderInfo(it.id, it.name, it.auth?.account(), errors[it.id], it.apiKey?.status(), it.downloads?.state(), it.auth?.browserSignIn == true) }

    context(_: Raise<ProviderError>)
    suspend fun signIn(id: String, redirectUri: String, anotherAccount: Boolean = false, requestConsent: Boolean = false): String {
        val auth = signInOf(id)
        return lock.withLock {
            running.remove(id)?.cancelAndJoin()
            errors.remove(id)
            attempt { auth.let { it.cancelSignIn(); it.signIn(redirectUri, anotherAccount, requestConsent) } }
        }
    }

    context(_: Raise<ProviderError>)
    suspend fun cancelSignIn(id: String) {
        val provider = provider(id)
        lock.withLock { attempt { provider.auth?.cancelSignIn() } }
    }

    context(_: Raise<ProviderError>)
    suspend fun completeSignIn(id: String, callbackUrl: String) {
        val auth = signInOf(id)
        lock.withLock { attempt { auth.completeSignIn(callbackUrl) } }
        changed(list())
    }

    suspend fun refresh() { changed(list()) }

    context(_: Raise<ProviderError>)
    suspend fun login(id: String): DeviceCode {
        val auth = signInOf(id)
        val code = CompletableDeferred<DeviceCode>()
        lock.withLock {
            running.remove(id)?.cancelAndJoin()
            auth.cancelSignIn()
            errors.remove(id)
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    log.info { "provider.signin.start provider=$id" }
                    auth.login { code.complete(it) }
                    log.info { "provider.signin.ok provider=$id" }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn { "provider.signin.failed provider=$id error=${e::class.simpleName}: ${e.message?.take(200)}" }
                    errors[id] = e.message ?: "Sign-in failed"
                    code.completeExceptionally(e)
                }
                changed(list())
            }
            job.invokeOnCompletion { running.removeExact(id, job); code.completeExceptionally(it ?: IllegalStateException("Sign-in ended")) }
            running[id] = job
            job.start()
        }
        return attempt { code.await() }
    }

    /** Stops a sign-in in progress first, so it can't save credentials after signing out. */
    context(_: Raise<ProviderError>)
    suspend fun logout(id: String) {
        val provider = provider(id)
        lock.withLock {
            running.remove(id)?.cancelAndJoin()
            attempt { provider.auth?.logout() }
        }
        changed(list())
    }

    context(_: Raise<ProviderError>)
    suspend fun saveApiKey(id: String, value: String) {
        val provider = provider(id)
        val key = provider.apiKey ?: raise(ProviderError.Invalid("${provider.name} doesn't use an API key"))
        attempt { key.save(value) }
        changed(list())
    }

    context(_: Raise<ProviderError>)
    fun download(id: String, model: String) = downloads(id).let { attempt(ProviderError::Conflict) { it.download(model) } }

    context(_: Raise<ProviderError>)
    fun cancelDownload(id: String) = downloads(id).cancel()

    context(_: Raise<ProviderError>)
    suspend fun removeModel(id: String, model: String) {
        val downloads = downloads(id)
        attempt(ProviderError::Conflict) { downloads.remove(model) }
        changed(list())
    }

    context(_: Raise<ProviderError>)
    private fun downloads(id: String) = provider(id).let { it.downloads ?: raise(ProviderError.Invalid("${it.name} downloads no models")) }

    context(_: Raise<ProviderError>)
    private fun signInOf(id: String) = provider(id).let { it.auth ?: raise(ProviderError.Invalid("${it.name} needs no sign-in")) }

    context(_: Raise<ProviderError>)
    private fun provider(id: String) = providers.firstOrNull { it.id == id } ?: raise(ProviderError.NoProvider(id))
}

/** A provider's own failure is worded for the user: bad input is [ProviderError.Invalid], a refused state is [state] of its message, and any other failure, such as an unreachable endpoint, is [ProviderError.Failed]. */
context(_: Raise<ProviderError>)
inline fun <T> attempt(state: (String) -> ProviderError = ProviderError::Failed, block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: IllegalArgumentException) {
    raise(ProviderError.Invalid(e.message ?: "Invalid request"))
} catch (e: IllegalStateException) {
    raise(state(e.message ?: "The provider failed"))
} catch (e: Exception) {
    raise(ProviderError.Failed(e.message ?: "The provider failed"))
}
