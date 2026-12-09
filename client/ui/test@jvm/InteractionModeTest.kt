package kinuvo.ui

import com.composables.ui.theme.InteractionMode
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.device.Platform
import kinuvo.ui.design.interactionMode
import kotlin.test.assertEquals

val InteractionModeTest by testSuite {
    for (platform in Platform.entries) for (pointer in listOf(false, true)) {
        val expected = when (platform) {
            Platform.Android, Platform.IOS -> InteractionMode.Touch
            Platform.MacOS, Platform.Windows, Platform.Linux -> InteractionMode.Pointer
            Platform.Web -> if (pointer) InteractionMode.Pointer else InteractionMode.Touch
            else -> InteractionMode.Pointer
        }
        test("$platform uses $expected styling with pointer $pointer") {
            assertEquals(expected, interactionMode(platform, pointer))
        }
    }
}
