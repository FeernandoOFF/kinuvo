package kinuvo.ui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.use
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.device.Platform
import kinuvo.protocol.device.currentPlatform
import kotlin.test.assertNotNull
import kotlin.test.assertNull

val DesktopShareTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("offers system sharing on macOS and Windows") {
        javax.swing.SwingUtilities.invokeAndWait {
            var share: ((String) -> Unit)? = null
            ImageComposeScene(100, 100, Density(1f), content = { share = rememberShare() }).use { scene ->
                scene.render()
                if (currentPlatform == Platform.Linux) assertNull(share) else assertNotNull(share)
            }
        }
    }
}
