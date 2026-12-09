package kinuvo.desktop

import dev.nucleusframework.updater.NucleusUpdater
import dev.nucleusframework.updater.UpdateInfo
import dev.nucleusframework.updater.UpdateLevel
import dev.nucleusframework.updater.UpdateResult
import dev.nucleusframework.updater.provider.GitHubProvider
import kinuvo.app.updates.AppUpdater
import kinuvo.app.updates.AvailableUpdate
import kinuvo.app.updates.InstallFailure
import kinuvo.app.updates.UpdateCheck
import kinuvo.app.updates.UpdateProgress
import kinuvo.app.updates.UpdateSource
import kinuvo.app.updates.UpdatedEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import java.io.File

/** Releases are `vX.Y.Z[-rc.N]` in the public repository; an rc build follows only rc tags, a stable build only stable ones. */
fun gitHubUpdater(): NucleusUpdater = NucleusUpdater { provider = GitHubProvider("FeernandoOFF", "kinuvo") }

/** [UpdateSource] over Nucleus: the hot-update, ZIP, AppImage and package installs are its own. */
class NucleusUpdateSource(private val updater: NucleusUpdater) : UpdateSource {
    override val supported: Boolean = updater.isUpdateSupported()
    override val currentVersion: String get() = updater.currentVersion

    override suspend fun check(): UpdateCheck = when (val result = updater.checkForUpdates()) {
        UpdateResult.NotAvailable -> UpdateCheck.NoUpdate
        is UpdateResult.Available -> UpdateCheck.Found(AvailableUpdate(result.info.version, result.level == UpdateLevel.MAJOR, result.info))
        is UpdateResult.Error -> UpdateCheck.Failed(result.exception.message ?: "Could not check for updates")
    }

    override fun download(update: AvailableUpdate): Flow<UpdateProgress> =
        updater.downloadUpdate(update.handle as UpdateInfo).map { UpdateProgress(it.percent.toFloat(), it.file?.absolutePath) }

    override fun install(file: String) = updater.installAndRestart(File(file))

    override val installedByOtherInstance: StateFlow<String?> get() = updater.pendingRestartVersion

    override fun restartToInstalled(): Boolean = updater.restartToInstalledVersion()

    override fun consumeUpdated(): UpdatedEvent? =
        updater.consumeUpdateEvent()?.let { UpdatedEvent(it.previousVersion, it.newVersion, it.updateLevel == UpdateLevel.MAJOR) }

    override fun consumeInstallFailure(): InstallFailure? =
        updater.consumeInstallFailure()?.let { InstallFailure(it.version, it.exitCode, it.output) }
}

fun desktopUpdates(scope: CoroutineScope): AppUpdater =
    AppUpdater(NucleusUpdateSource(gitHubUpdater()), scope).also { it.start() }
