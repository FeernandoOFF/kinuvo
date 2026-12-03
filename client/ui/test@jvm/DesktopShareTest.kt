package kinuvo.ui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import kinuvo.protocol.device.Platform
import kinuvo.protocol.device.currentPlatform
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopShareTest {
    @AfterTest fun restore() { textSharer = {} }

    @Test fun sharesTextThroughTheSystemSheetWhereOneExists() = runBlocking<Unit> {
        val shared = CompletableDeferred<String>()
        textSharer = { shared.complete(it) }
        var share: ((String) -> Unit)? = null
        val scene = ImageComposeScene(100, 100, Density(1f), content = { share = rememberShare() })
        try {
            scene.render()
            if (currentPlatform == Platform.Linux) assertNull(share)
            else share?.let {
                it("kinuvo://pair?server=x&code=ABCD")
                scene.render()
                assertEquals("kinuvo://pair?server=x&code=ABCD", withTimeout(5_000) { shared.await() })
            }
        } finally {
            scene.close()
        }
    }
}
