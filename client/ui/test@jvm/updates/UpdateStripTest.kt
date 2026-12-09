package kinuvo.ui.updates

import kinuvo.ui.updates.UpdateStripTestFixture.FakeUpdates

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import kinuvo.app.updates.AppUpdates
import kinuvo.app.updates.InstallFailure
import kinuvo.app.updates.UpdateState
import kinuvo.app.updates.UpdatedEvent
import kinuvo.ui.design.KinuvoTheme
import kinuvo.ui.design.LocalStrips
import kinuvo.ui.design.StripHost
import kinuvo.ui.design.Strips
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private class UpdateStripTestFixture {
    class FakeUpdates(initial: UpdateState, var updated: UpdatedEvent? = null, var failure: InstallFailure? = null) : AppUpdates {
        override val state = MutableStateFlow(initial)
        override val currentVersion = "0.2.0"
        var restarts = 0
        var downloads = 0
        override fun checkNow() {}
        override fun download() { downloads++ }
        override fun restart() { restarts++ }
        override fun consumeUpdated() = updated.also { updated = null }
        override fun consumeInstallFailure() = failure.also { failure = null }
    }

    fun scene(updates: FakeUpdates, dark: Boolean = false, block: ImageComposeScene.() -> Unit) = javax.swing.SwingUtilities.invokeAndWait {
        ImageComposeScene(900, 160, Density(1f), content = {
            KinuvoTheme(dark = dark) {
                val strips = remember { Strips() }
                CompositionLocalProvider(LocalStrips provides strips) {
                    Column(Modifier.fillMaxSize()) { StripHost(strips) }
                    UpdateStrip(updates)
                }
            }
        }).use { s -> repeat(6) { s.render(it * 100_000_000L) }; s.block() }
    }

    fun ImageComposeScene.nodes(): List<SemanticsNode> {
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        return semanticsOwners.flatMap { flatten(it.unmergedRootSemanticsNode) }
    }

    fun ImageComposeScene.node(label: String) = nodes().firstOrNull {
        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
    }

    fun ImageComposeScene.click(label: String) {
        var target = requireNotNull(node(label)) { "Missing $label" }
        while (target.config.getOrNull(SemanticsActions.OnClick) == null) target = requireNotNull(target.parent)
        target.config[SemanticsActions.OnClick].action!!.invoke()
    }

    fun ImageComposeScene.screenshot(name: String) {
        File("build/screens").apply { mkdirs() }.resolve("$name.png").writeBytes(render(2_000_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
    }
}

val UpdateStripTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { UpdateStripTestFixture() } asContextForEach {
        test("ready to restart offers restart and later") {
            with(it) {
                val updates = FakeUpdates(UpdateState.ReadyToRestart("0.3.0"))
                scene(updates) {
                    assertNotNull(node("Kinuvo 0.3.0 is ready"))
                    screenshot("update-ready")
                    click("Restart")
                    assertEquals(1, updates.restarts)
                    click("Later")
                    repeat(6) { render((10 + it) * 100_000_000L) }
                    assertNull(node("Kinuvo 0.3.0 is ready"))
                }
            }
        }

        test("a major version waits for download") {
            with(it) {
                val updates = FakeUpdates(UpdateState.AwaitingApproval("1.0.0"))
                scene(updates, dark = true) {
                    screenshot("update-major-dark")
                    click("Download")
                    assertEquals(1, updates.downloads)
                    updates.state.value = UpdateState.Downloading("1.0.0", 42f)
                    repeat(4) { render((10 + it) * 100_000_000L) }
                    assertNotNull(node("Downloading Kinuvo 1.0.0… 42%"))
                }
            }
        }

        test("minor downloads stay quiet") {
            with(it) {
                scene(FakeUpdates(UpdateState.Downloading("0.2.1", 10f))) { assertNull(node("Downloading Kinuvo 0.2.1… 10%")) }
            }
        }

        test("a failed linux install is shown") {
            with(it) {
                scene(FakeUpdates(UpdateState.UpToDate, failure = InstallFailure("0.3.0", 1, "dpkg error"))) {
                    assertNotNull(node("Update to 0.3.0 failed"))
                    screenshot("update-failed")
                }
            }
        }

        test("the first launch after an update says so") {
            with(it) {
                scene(FakeUpdates(UpdateState.UpToDate, updated = UpdatedEvent("0.2.0", "0.3.0", major = false))) {
                    assertNotNull(node("Updated to Kinuvo 0.3.0"))
                }
            }
        }
    }
}
