package kinuvo.ui.e2e

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.test.TestResult
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

private const val SCALE = 2f

/** Runs [block] on a 390×844dp phone screen. */
@OptIn(ExperimentalTestApi::class)
internal fun runPhoneTest(block: suspend ComposeUiTest.() -> Unit): TestResult =
    runSkikoComposeUiTest(Size(390 * SCALE, 844 * SCALE), Density(SCALE)) { block() }

/** Runs [block] on a 1440×900dp desktop window. */
@OptIn(ExperimentalTestApi::class)
internal fun runDesktopTest(block: suspend ComposeUiTest.() -> Unit): TestResult =
    runSkikoComposeUiTest(Size(1440 * SCALE, 900 * SCALE), Density(SCALE)) { block() }

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.capturePng(): ByteArray =
    Image.makeFromBitmap((this as SkikoComposeUiTest).captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)!!.bytes

/** Saves the screen to `build/screens/flows/<name>.png`. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.saveScreenshot(name: String) {
    File("build/screens/flows/$name.png").apply { parentFile.mkdirs() }.writeBytes(capturePng())
}

// Font rendering (notably FontFamily.Monospace, which isn't bundled) differs between macOS and Linux,
// so goldens are kept per OS; CI (ubuntu) is the source of truth and `record-screens` renders its goldens.
private val currentOs = System.getProperty("os.name").orEmpty().let {
    when {
        it.startsWith("Mac") -> "macos"
        it.startsWith("Windows") -> "windows"
        else -> "linux"
    }
}

private val recordScreens = System.getProperty("kinuvo.screens.record") == "true"
private val isCi = !System.getenv("CI").isNullOrBlank()

// Anti-aliasing shifts a border pixel by a shade or two; a real regression moves far more of the image.
private const val CHANNEL_TOLERANCE = 16
private const val MAX_DIFF_RATIO = 0.01

private fun goldenFile(name: String) = File("test@jvm/screens/$name.$currentOs.png")

/**
 * Compares the screen with its committed golden `client/ui/test@jvm/screens/<name>.<os>.png`, within
 * [CHANNEL_TOLERANCE] per channel and [MAX_DIFF_RATIO] of the image's pixels (anti-aliasing noise).
 * `-Pkinuvo.screens.record=true` (the `record-screens` workflow) writes the golden instead of comparing; a missing
 * golden fails in CI and is recorded locally. On a mismatch, `build/screens/diff/` gets the actual capture and a
 * red-highlighted diff. See client/AGENTS.md for recording goldens.
 */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertScreenshot(name: String) {
    val actual = capturePng()
    val golden = goldenFile(name)
    if (recordScreens || (!golden.isFile && !isCi)) {
        golden.apply { parentFile.mkdirs() }.writeBytes(actual)
        return
    }
    if (!golden.isFile) {
        throw AssertionError("No golden for '$name' on $currentOs (${golden.path}); run the record-screens workflow and commit client/ui/test@jvm/screens/.")
    }
    val expected = ImageIO.read(ByteArrayInputStream(golden.readBytes()))
    val actualImage = ImageIO.read(ByteArrayInputStream(actual))
    if (expected.width != actualImage.width || expected.height != actualImage.height) {
        throw AssertionError("Screenshot '$name' is ${actualImage.width}x${actualImage.height}, golden is ${expected.width}x${expected.height}")
    }
    val diff = BufferedImage(expected.width, expected.height, BufferedImage.TYPE_INT_ARGB)
    var differing = 0
    for (y in 0 until expected.height) for (x in 0 until expected.width) {
        val e = expected.getRGB(x, y)
        val a = actualImage.getRGB(x, y)
        val mismatch = listOf(16, 8, 0).any { shift -> abs(((e shr shift) and 0xFF) - ((a shr shift) and 0xFF)) > CHANNEL_TOLERANCE }
        diff.setRGB(x, y, if (mismatch) 0xFFFF0000.toInt() else a)
        if (mismatch) differing++
    }
    val ratio = differing.toDouble() / (expected.width * expected.height)
    if (ratio > MAX_DIFF_RATIO) {
        val dir = File("build/screens/diff").apply { mkdirs() }
        File(dir, "$name.actual.png").writeBytes(actual)
        ImageIO.write(diff, "png", File(dir, "$name.diff.png"))
        throw AssertionError(
            "Screenshot '$name' differs from its golden by ${"%.2f".format(ratio * 100)}% of pixels " +
                "(max ${MAX_DIFF_RATIO * 100}%); see build/screens/diff/$name.{actual,diff}.png",
        )
    }
}
