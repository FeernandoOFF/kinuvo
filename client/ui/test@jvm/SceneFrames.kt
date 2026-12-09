package kinuvo.ui

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import java.awt.Toolkit
import java.util.WeakHashMap
import javax.swing.Timer
import kotlin.test.assertTrue

private val frameTimes = WeakHashMap<ImageComposeScene, Long>()

internal fun ImageComposeScene.renderTestFrame(): org.jetbrains.skia.Image {
    val time = (frameTimes[this] ?: 0L) + 16_666_667L
    frameTimes[this] = time
    Snapshot.sendApplyNotifications()
    return render(time)
}

internal fun ImageComposeScene.renderFrames(count: Int) {
    repeat(count) { renderTestFrame() }
}

internal fun ImageComposeScene.renderUntil(description: String, condition: () -> Boolean) {
    val loop = Toolkit.getDefaultToolkit().systemEventQueue.createSecondaryLoop()
    var done = false
    var failure: Throwable? = null
    val frames = Timer(1) {
        try {
            renderTestFrame()
            if (condition()) { done = true; loop.exit() }
        } catch (error: Throwable) { failure = error; loop.exit() }
    }
    val timeout = Timer(15_000) { loop.exit() }.apply { isRepeats = false }
    try {
        frames.start(); timeout.start(); loop.enter()
    } finally { frames.stop(); timeout.stop() }
    failure?.let { throw it }
    assertTrue(done, description)
}
