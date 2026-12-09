package kinuvo.app.updates

import kotlinx.coroutines.flow.StateFlow

/** Where an app update stands. Hosts that cannot update themselves stay [Unsupported]. */
sealed interface UpdateState {
    /** A development run, a store build or a platform without self-update: show nothing. */
    data object Unsupported : UpdateState

    /** Up to date, or not checked yet. */
    data object UpToDate : UpdateState

    data object Checking : UpdateState

    /** A major version is available; nothing downloads until [AppUpdates.download] is called. */
    data class AwaitingApproval(val version: String) : UpdateState

    data class Downloading(val version: String, val percent: Float) : UpdateState

    /**
     * Downloaded (or installed by another running instance): [AppUpdates.restart] installs it and relaunches.
     * [major] marks a major version and [byOtherInstance] one that another instance already installed.
     */
    data class ReadyToRestart(val version: String, val major: Boolean = false, val byOtherInstance: Boolean = false) : UpdateState

    /** The last check or download failed; the next scheduled check tries again. */
    data class Failed(val message: String) : UpdateState
}

/** The first launch after an update, for a "what's new" notice. */
data class UpdatedEvent(val previousVersion: String, val version: String, val major: Boolean)

/** An install that ran and failed (Linux packages install after the app exits). [exitCode] 126 means the password prompt was dismissed. */
data class InstallFailure(val version: String?, val exitCode: Int, val output: String)

/** The app's own updates: checked at launch and every few hours, downloaded in the background. */
interface AppUpdates {
    val state: StateFlow<UpdateState>

    /** The running version as the updater sees it, or null where updates are unsupported. */
    val currentVersion: String?

    /** Checks now instead of at the next interval; ignored while checking, downloading or ready to restart. */
    fun checkNow()

    /** Starts downloading the version in [UpdateState.AwaitingApproval]. */
    fun download()

    /** Installs the downloaded version and relaunches; only acts in [UpdateState.ReadyToRestart]. */
    fun restart()

    /** Non-null once, on the first launch after an update. */
    fun consumeUpdated(): UpdatedEvent?

    /** Non-null once, when the last install failed. */
    fun consumeInstallFailure(): InstallFailure?
}
