package kinuvo.app.updates

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** A newer version found by an [UpdateSource]; [handle] is the source's own record of it. */
class AvailableUpdate(val version: String, val major: Boolean, val handle: Any)

sealed interface UpdateCheck {
    data object NoUpdate : UpdateCheck
    data class Found(val update: AvailableUpdate) : UpdateCheck
    data class Failed(val message: String) : UpdateCheck
}

/** [file] is set on the last report, once the download is verified and staged. */
class UpdateProgress(val percent: Float, val file: String?)

/** The platform's updater behind [AppUpdater]. */
interface UpdateSource {
    val supported: Boolean
    val currentVersion: String
    suspend fun check(): UpdateCheck
    fun download(update: AvailableUpdate): Flow<UpdateProgress>
    fun install(file: String)

    /** The version another running instance installed, or null. */
    val installedByOtherInstance: StateFlow<String?>
    fun restartToInstalled(): Boolean
    fun consumeUpdated(): UpdatedEvent?
    fun consumeInstallFailure(): InstallFailure?
}

/**
 * Checks [source] a little after [start] and every [checkEvery], downloads minor and patch versions at once and holds a
 * major one until [download]. Does nothing when the source is unsupported.
 */
class AppUpdater(
    private val source: UpdateSource,
    private val scope: CoroutineScope,
    private val checkEvery: Duration = 4.hours,
    private val firstCheckAfter: Duration = 15.seconds,
) : AppUpdates {
    private val mutableState = MutableStateFlow<UpdateState>(if (source.supported) UpdateState.UpToDate else UpdateState.Unsupported)
    override val state: StateFlow<UpdateState> = mutableState.asStateFlow()
    override val currentVersion: String? get() = source.currentVersion.takeIf { source.supported }

    private val busy = Mutex()
    private var pending: AvailableUpdate? = null
    private var staged: String? = null
    private var started = false

    fun start() {
        if (!source.supported || started) return
        started = true
        scope.launch {
            source.installedByOtherInstance.collect { version ->
                if (version != null) mutableState.update { it as? UpdateState.ReadyToRestart ?: UpdateState.ReadyToRestart(version, byOtherInstance = true) }
            }
        }
        scope.launch {
            delay(firstCheckAfter)
            while (true) {
                check()
                delay(checkEvery)
            }
        }
    }

    /** Another instance's install wins: a check or download finishing later must not hide its restart prompt. */
    private fun publish(state: UpdateState) {
        mutableState.update { if (it is UpdateState.ReadyToRestart && it.byOtherInstance) it else state }
    }

    override fun checkNow() {
        if (source.supported) scope.launch { check() }
    }

    private suspend fun check() {
        busy.withLock {
            val now = mutableState.value
            // A major version waiting for a yes keeps being checked, so a newer release replaces it.
            val awaiting = now is UpdateState.AwaitingApproval
            if (now !is UpdateState.UpToDate && now !is UpdateState.Failed && !awaiting) return
            if (!awaiting) publish(UpdateState.Checking)
            when (val result = source.check()) {
                UpdateCheck.NoUpdate -> publish(UpdateState.UpToDate)
                is UpdateCheck.Failed -> if (!awaiting) publish(UpdateState.Failed(result.message))
                is UpdateCheck.Found -> {
                    pending = result.update
                    if (result.update.major) publish(UpdateState.AwaitingApproval(result.update.version))
                    else fetch(result.update)
                }
            }
        }
    }

    override fun download() {
        val update = pending ?: return
        if (mutableState.value !is UpdateState.AwaitingApproval) return
        scope.launch { busy.withLock { if (mutableState.value is UpdateState.AwaitingApproval) fetch(update) } }
    }

    private suspend fun fetch(update: AvailableUpdate) {
        publish(UpdateState.Downloading(update.version, 0f))
        try {
            source.download(update).collect { progress ->
                val file = progress.file
                if (file != null) {
                    staged = file
                    publish(UpdateState.ReadyToRestart(update.version, update.major))
                } else {
                    publish(UpdateState.Downloading(update.version, progress.percent))
                }
            }
            if (mutableState.value !is UpdateState.ReadyToRestart) publish(UpdateState.Failed("The update download ended without a file"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            publish(UpdateState.Failed(e.message ?: "The update download failed"))
        }
    }

    override fun restart() {
        val ready = mutableState.value as? UpdateState.ReadyToRestart ?: return
        val file = staged
        if (ready.byOtherInstance || file == null) source.restartToInstalled() else source.install(file)
    }

    override fun consumeUpdated(): UpdatedEvent? = source.consumeUpdated()

    override fun consumeInstallFailure(): InstallFailure? = source.consumeInstallFailure()
}

/** Updates a host cannot or does not do: [AppUpdates.state] stays [UpdateState.Unsupported]. */
object NoAppUpdates : AppUpdates {
    override val state: StateFlow<UpdateState> = MutableStateFlow(UpdateState.Unsupported)
    override val currentVersion: String? = null
    override fun checkNow() {}
    override fun download() {}
    override fun restart() {}
    override fun consumeUpdated(): UpdatedEvent? = null
    override fun consumeInstallFailure(): InstallFailure? = null
}
