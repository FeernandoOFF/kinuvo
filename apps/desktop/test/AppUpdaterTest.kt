package kinuvo.desktop

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import dev.nucleusframework.updater.testing.FeedFault
import dev.nucleusframework.updater.testing.UpdateFeedServer
import kinuvo.app.updates.AppUpdater
import kinuvo.app.updates.AvailableUpdate
import kinuvo.app.updates.InstallFailure
import kinuvo.app.updates.UpdateCheck
import kinuvo.app.updates.UpdateProgress
import kinuvo.app.updates.UpdateSource
import kinuvo.app.updates.UpdateState
import kinuvo.app.updates.UpdatedEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

private class FakeSource(
    override val supported: Boolean = true,
    var check: UpdateCheck = UpdateCheck.NoUpdate,
    val downloads: Flow<UpdateProgress> = flow { emit(UpdateProgress(100f, "/tmp/update.zip")) },
) : UpdateSource {
    override val currentVersion = "1.0.0"
    override val installedByOtherInstance = MutableStateFlow<String?>(null)
    var installed: String? = null
    var handedOff = 0
    var checks = 0
    var downloaded = 0
    @Volatile var gate: CompletableDeferred<Unit>? = null
    override suspend fun check(): UpdateCheck { checks++; gate?.await(); return check }
    override fun download(update: AvailableUpdate): Flow<UpdateProgress> { downloaded++; return downloads }
    override fun install(file: String) { installed = file }
    override fun restartToInstalled(): Boolean { handedOff++; return true }
    override fun consumeUpdated(): UpdatedEvent? = null
    override fun consumeInstallFailure(): InstallFailure? = null
}

private class AppUpdaterTestFixture {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

     fun stop() = scope.cancel()

    fun updater(source: UpdateSource) = AppUpdater(source, scope, checkEvery = 1.hours, firstCheckAfter = 1.milliseconds)

    suspend fun AppUpdater.until(done: (UpdateState) -> Boolean) = withTimeout(10_000) { state.first(done) }

    fun feedArtifact(): File {
        val os = System.getProperty("os.name").lowercase()
        val arch = if (System.getProperty("os.arch").lowercase().let { "aarch64" in it || "arm64" in it }) "arm64" else "x64"
        val name = when {
            "mac" in os -> "Kinuvo-desktop-macos-$arch.zip"
            "win" in os -> "Kinuvo-desktop-windows-$arch.exe"
            else -> "Kinuvo-desktop-linux-$arch.AppImage"
        }
        return File(Files.createTempDirectory("kinuvo-update-").toFile(), name).apply { writeBytes(ByteArray(4096) { (it * 7).toByte() }) }
    }

    fun feedUpdater(feed: UpdateFeedServer): AppUpdater {
        System.setProperty("nucleus.updater.feedUrl", feed.baseUrl)
        val nucleus = dev.nucleusframework.updater.NucleusUpdater {
            provider = dev.nucleusframework.updater.provider.GitHubProvider("FeernandoOFF", "kinuvo")
            currentVersion = "1.0.0"
            differentialDownload = false
        }
        return updater(NucleusUpdateSource(nucleus)).also { it.start() }
    }

     fun clearFeed() { System.clearProperty("nucleus.updater.feedUrl") }
}

val AppUpdaterTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AppUpdaterTestFixture() } closeWith { stop(); clearFeed() } asContextForEach {
        test("unsupported host never checks") {
            with(it) {
                runBlocking<Unit> {
                    val source = FakeSource(supported = false)
                    val updater = updater(source).also { it.start() }
                    updater.checkNow()
                    assertEquals(UpdateState.Unsupported, updater.state.value)
                    assertNull(updater.currentVersion)
                    assertEquals(0, source.checks)
                }
            }
        }

        test("minor update downloads and restarts installs") {
            with(it) {
                runBlocking<Unit> {
                    val source = FakeSource(check = UpdateCheck.Found(AvailableUpdate("1.1.0", major = false, handle = Unit)))
                    val updater = updater(source).also { it.start() }
                    assertEquals(UpdateState.ReadyToRestart("1.1.0"), updater.until { it is UpdateState.ReadyToRestart })
                    updater.restart()
                    assertEquals("/tmp/update.zip", source.installed)
                }
            }
        }

        test("a waiting major update is replaced by a newer one and survives a failed check") {
            with(it) {
                runBlocking<Unit> {
                    val source = FakeSource(check = UpdateCheck.Found(AvailableUpdate("2.0.0", major = true, handle = Unit)))
                    val updater = updater(source).also { it.start() }
                    updater.until { it == UpdateState.AwaitingApproval("2.0.0") }
                    source.check = UpdateCheck.Failed("offline")
                    val checks = source.checks
                    updater.checkNow()
                    withTimeout(10_000) { while (source.checks == checks) delay(10) }
                    assertEquals(UpdateState.AwaitingApproval("2.0.0"), updater.state.value)
                    source.check = UpdateCheck.Found(AvailableUpdate("3.0.0", major = true, handle = Unit))
                    updater.checkNow()
                    updater.until { it == UpdateState.AwaitingApproval("3.0.0") }
                    assertEquals(0, source.downloaded)
                }
            }
        }

        test("another instance's install survives a check that finishes later") {
            with(it) {
                runBlocking<Unit> {
                    val source = FakeSource()
                    val updater = updater(source).also { it.start() }
                    withTimeout(10_000) { while (source.checks < 1) delay(10) }
                    updater.until { it == UpdateState.UpToDate }
                    source.gate = CompletableDeferred()
                    updater.checkNow()
                    updater.until { it == UpdateState.Checking }
                    source.installedByOtherInstance.value = "1.2.0"
                    updater.until { it is UpdateState.ReadyToRestart }
                    source.gate!!.complete(Unit)
                    delay(200)
                    assertEquals(UpdateState.ReadyToRestart("1.2.0", byOtherInstance = true), updater.state.value)
                }
            }
        }

        test("major update waits for approval") {
            with(it) {
                runBlocking<Unit> {
                    val source = FakeSource(check = UpdateCheck.Found(AvailableUpdate("2.0.0", major = true, handle = Unit)))
                    val updater = updater(source).also { it.start() }
                    assertEquals(UpdateState.AwaitingApproval("2.0.0"), updater.until { it is UpdateState.AwaitingApproval })
                    assertEquals(0, source.downloaded)
                    updater.restart()
                    assertNull(source.installed)
                    updater.download()
                    assertEquals(UpdateState.ReadyToRestart("2.0.0", major = true), updater.until { it is UpdateState.ReadyToRestart })
                }
            }
        }

        test("failed check is retried by check now") {
            with(it) {
                runBlocking<Unit> {
                    val source = FakeSource(check = UpdateCheck.Failed("offline"))
                    val updater = updater(source).also { it.start() }
                    assertEquals(UpdateState.Failed("offline"), updater.until { it is UpdateState.Failed })
                    source.check = UpdateCheck.NoUpdate
                    updater.checkNow()
                    updater.until { it == UpdateState.UpToDate }
                }
            }
        }

        test("update installed by another instance hands off") {
            with(it) {
                runBlocking<Unit> {
                    val source = FakeSource()
                    val updater = updater(source).also { it.start() }
                    source.installedByOtherInstance.value = "1.2.0"
                    assertEquals(UpdateState.ReadyToRestart("1.2.0", byOtherInstance = true), updater.until { it is UpdateState.ReadyToRestart })
                    updater.restart()
                    assertEquals(1, source.handedOff)
                    assertNull(source.installed)
                }
            }
        }

        test("download without a file fails") {
            with(it) {
                runBlocking<Unit> {
                    val source = FakeSource(
                        check = UpdateCheck.Found(AvailableUpdate("1.1.0", major = false, handle = Unit)),
                        downloads = flow { emit(UpdateProgress(50f, null)) },
                    )
                    val updater = updater(source).also { it.start() }
                    assertIs<UpdateState.Failed>(updater.until { it is UpdateState.Failed })
                }
            }
        }

        test("nucleus feed minor update downloads and verifies") {
            with(it) {
                runBlocking<Unit> {
                    UpdateFeedServer().use { feed ->
                        val artifact = feedArtifact()
                        feed.publish("1.1.0", artifact)
                        val updater = feedUpdater(feed)
                        assertEquals(UpdateState.ReadyToRestart("1.1.0"), updater.until { it is UpdateState.ReadyToRestart })
                        assertTrue(feed.requests.any { it.path.endsWith(artifact.name) })
                    }
                }
            }
        }

        test("nucleus feed major waits and download fault is retried") {
            with(it) {
                runBlocking<Unit> {
                    UpdateFeedServer().use { feed ->
                        val artifact = feedArtifact()
                        feed.publish("2.0.0", artifact)
                        feed.fault(FeedFault.Status(503), path = artifact.name, times = 1)
                        val updater = feedUpdater(feed)
                        assertEquals(UpdateState.AwaitingApproval("2.0.0"), updater.until { it is UpdateState.AwaitingApproval })
                        updater.download()
                        assertIs<UpdateState.Failed>(updater.until { it is UpdateState.Failed })
                        updater.checkNow()
                        updater.until { it is UpdateState.AwaitingApproval }
                        updater.download()
                        assertEquals(UpdateState.ReadyToRestart("2.0.0", major = true), updater.until { it is UpdateState.ReadyToRestart })
                    }
                }
            }
        }
    }
}
