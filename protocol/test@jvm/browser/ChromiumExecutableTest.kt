package kinuvo.protocol.browser

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.device.Platform
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

val ChromiumExecutableTest by testSuite {
    for (root in listOf("ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA")) {
        for (browser in listOf("Google\\Chrome\\Application\\chrome.exe", "Microsoft\\Edge\\Application\\msedge.exe",
            "BraveSoftware\\Brave-Browser\\Application\\brave.exe", "Chromium\\Application\\chrome.exe")) {
            test("finds $browser in $root") {
                val path = "C:\\Apps\\$browser"
                assertEquals(path, findChromium(mapOf(root to "C:\\Apps"), Platform.Windows, emptyList(), { it == path }))
            }
        }
    }
    data class Location(val platform: Platform, val directories: List<String>, val executable: String)
    val locations = listOf(Location(Platform.Windows, listOf("C:\\bin"), "C:\\bin\\msedge.exe")) +
        listOf("google-chrome", "google-chrome-stable", "chromium", "chromium-browser",
            "microsoft-edge", "microsoft-edge-stable", "brave-browser").map { Location(Platform.Linux, listOf("/usr/bin"), "/usr/bin/$it") } +
        Location(Platform.Linux, emptyList(), "/snap/bin/chromium") +
        listOf("Google Chrome", "Chromium", "Microsoft Edge", "Brave Browser").map {
            Location(Platform.MacOS, emptyList(), "/Applications/$it.app/Contents/MacOS/$it")
        }
    for (location in locations) {
        test("finds ${location.executable} on ${location.platform}") {
            assertEquals(location.executable, findChromium(emptyMap(), location.platform, location.directories, { it == location.executable }))
        }
    }

    test("override wins and must be executable") {
        assertEquals("/custom", findChromium(mapOf("KINUVO_BROWSER_EXECUTABLE" to "/custom"),
            Platform.Linux, listOf("/usr/bin"), { true }, { error("unused") }))
        assertFailsWith<IllegalArgumentException> {
            findChromium(mapOf("KINUVO_BROWSER_EXECUTABLE" to "/missing"), Platform.Windows, emptyList(), { false })
        }
    }

    test("fallback and none found") {
        assertEquals("/fallback", findChromium(emptyMap(), Platform.MacOS, emptyList(), { it == "/fallback" }, { "/fallback" }))
        assertNull(findChromium(emptyMap(), Platform.Linux, emptyList(), { false }, { "/missing" }))
    }

    test("existing browser choice wins") {
        assertEquals("/existing/chrome", findChromium(emptyMap(), Platform.Linux,
            listOf("/usr/bin"), { true }, { "/existing/chrome" }))
    }

    test("chrome before snap and other path browsers") {
        assertEquals("/usr/bin/google-chrome", findChromium(emptyMap(), Platform.Linux,
            listOf("/snap/bin", "/usr/bin"), { it == "/snap/bin/chromium" || it == "/usr/bin/google-chrome" }))
        assertEquals("/opt/google/chrome/chrome", findChromium(emptyMap(), Platform.Linux,
            listOf("/snap/bin"), { it == "/snap/bin/chromium" || it == "/opt/google/chrome/chrome" }))
    }

    test("platform path separator") {
        assertEquals("D:\\bin\\msedge.exe", findChromium(
            mapOf("PATH" to "C:\\bin;D:\\bin"), Platform.Windows,
            executable = { it == "D:\\bin\\msedge.exe" }))
    }

    test("first candidate wins") {
        assertEquals("C:\\Apps\\Google\\Chrome\\Application\\chrome.exe",
            findChromium(mapOf("ProgramFiles" to "C:\\Apps"), Platform.Windows, listOf("C:\\bin"), { true }))
        assertEquals("/first/google-chrome",
            findChromium(emptyMap(), Platform.Linux, listOf("/first", "/second"), { it.startsWith("/first/") || it.startsWith("/second/") }))
    }
}
