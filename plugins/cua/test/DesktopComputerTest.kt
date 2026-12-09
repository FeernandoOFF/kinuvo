package kinuvo.plugins.cua

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.computer.*
import kinuvo.protocol.device.*
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.test.*

private class DesktopComputerTestFixture {
    var legacy = false
    var captureError: String? = null
    val calls = mutableListOf<Pair<String, JsonObject>>()
    val png = java.io.ByteArrayOutputStream().also {
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(4, 2, java.awt.image.BufferedImage.TYPE_INT_ARGB), "png", it)
    }.toByteArray()
    inner class DriverFixture : Driver  {
        override suspend fun parameters(tool: String) = if (legacy) when (tool) {
            "get_desktop_state" -> setOf("session")
            "list_apps", "list_windows" -> emptySet()
            "get_window_state" -> setOf("session", "pid", "window_id", "include_screenshot", "max_elements")
            "click" -> setOf("session", "scope", "pid", "window_id", "element_token", "x", "y", "count", "button")
            "hotkey" -> setOf("session", "pid", "window_id", "keys")
            "press_key" -> setOf("session", "pid", "window_id", "key")
            "drag" -> setOf("session", "pid", "window_id", "from_x", "from_y", "to_x", "to_y", "duration_ms")
            "scroll" -> setOf("session", "pid", "window_id", "element_token", "x", "y", "direction")
            else -> emptySet()
        } else when (tool) {
            "right_click" -> setOf("session", "pid", "window_id", "element_token", "x", "y")
            "set_value" -> setOf("session", "pid", "window_id", "element_token", "value")
            "invoke_menu" -> setOf("session", "pid", "window_id", "path")
            "clipboard_read" -> setOf("session", "include_text")
            "clipboard_write" -> setOf("session", "text")
            "set_window_frame" -> setOf("session", "pid", "window_id", "x", "y", "width", "height")
            "kill_app" -> setOf("session", "pid")
            else -> null
        }
        override suspend fun call(tool: String, args: JsonObject): JsonObject {
            parameters(tool)?.let { assertTrue(args.keys.all { key -> key in it }, "$tool received unsupported arguments: ${args.keys - it}") }
            calls += tool to args
            if (tool == "get_desktop_state" && captureError != null) return buildJsonObject { put("error", captureError) }
            return when (tool) {
                "get_desktop_state" -> json("""{"capture_id":"c1","screen_width":1000,"screen_height":500,"screenshot_width":500,"screenshot_height":250,"scale_factor":2.0,"screenshot_png_b64":"${Base64.encode(png)}"}""")
                "list_windows" -> json("""{"windows":[
                    {"app_name":"Cua Driver","pid":1,"window_id":1,"is_on_screen":true,"layer":0,"z_index":99,"title":"","bounds":{"x":0,"y":0,"width":1000,"height":500}},
                    {"app_name":"Calculator","pid":7,"window_id":70,"is_on_screen":true,"layer":0,"z_index":50,"title":"Calculator","bounds":{"x":100,"y":50,"width":200,"height":300}},
                    {"app_name":"Notes","pid":8,"window_id":80,"is_on_screen":false,"layer":0,"z_index":60,"title":"","bounds":{"x":0,"y":0,"width":400,"height":400}}]}""")
                "list_apps" -> json("""{"apps":[{"name":"Notes","bundle_id":"com.apple.Notes","pid":8,"running":true,"active":false},{"name":"Calculator","bundle_id":"com.apple.calculator","pid":7,"running":true,"active":true},{"name":"Mail","bundle_id":"com.apple.mail","pid":0,"running":false,"active":false}]}""")
                "get_window_state" -> json("""{"elements":[{"element_index":0,"role":"AXButton","label":"7","frame":{"x":20,"y":40,"w":40,"h":20},"element_token":"t7","actions":["AXPress"]}]}""")
                "clipboard_read" -> json("""{"text":"clipboard text","types":["public.utf8-plain-text"]}""")
                else -> JsonObject(emptyMap())
            }
        }
    }
    val driver = DriverFixture()
    val computer = DesktopComputer { driver }

    fun json(text: String) = Json.parseToJsonElement(text).jsonObject
}

val DesktopComputerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { DesktopComputerTestFixture() } asContextForEach {
        test("capabilities and read tools need no screenshot", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    if (computer.platform != "macOS") return@test
                    val state = computer.perform(ComputerRequest(screenshot = false, elements = false)).screen!!
                    assertEquals(ComputerActionKind.mac, state.actions)
                    assertTrue(calls.none { it.first == "get_desktop_state" || it.first == "get_window_state" })
                    val apps = computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.ListApps))).apps!!
                    assertEquals("com.apple.calculator", apps.single { it.frontmost }.id)
                    assertEquals(false, apps.single { it.name == "Mail" }.running)
                    val windows = computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.ListWindows))).windows!!
                    assertEquals(100, windows.single { it.id == 70L }.x)
                    val clipboard = computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.ClipboardRead)))
                    assertEquals("clipboard text", clipboard.clipboard)
                    assertEquals(true, calls.last().second["include_text"]?.jsonPrimitive?.boolean)
                    assertTrue(calls.none { it.first == "get_desktop_state" })
                }
            }
        }

        test("new actions use the drivers exact target and value parameters", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    if (computer.platform != "macOS") return@test
                    val capture = computer.perform(ComputerRequest()).screen!!.capture
                    suspend fun act(action: ComputerAction, app: String? = "Calculator") {
                        assertEquals(DeviceToolStatus.Ready, computer.perform(ComputerRequest(action, capture, app = app)).status)
                    }
                    act(ComputerAction(ComputerActionKind.RightClick, element = 1))
                    assertEquals("t7", calls.last { it.first == "right_click" }.second["element_token"]?.jsonPrimitive?.content)
                    act(ComputerAction(ComputerActionKind.RightClick, x = 100, y = 50))
                    val click = calls.last { it.first == "right_click" }.second
                    assertEquals(listOf(7, 70, 50, 25), listOf("pid", "window_id", "x", "y").map { click[it]?.jsonPrimitive?.int })
                    act(ComputerAction(ComputerActionKind.SetValue, element = 1, text = ""))
                    val value = calls.last { it.first == "set_value" }.second
                    assertEquals("", value["value"]?.jsonPrimitive?.content)
                    assertEquals("t7", value["element_token"]?.jsonPrimitive?.content)
                    act(ComputerAction(ComputerActionKind.InvokeMenu, path = listOf("File", "New")))
                    val menu = calls.last { it.first == "invoke_menu" }.second
                    assertEquals(listOf("File", "New"), menu["path"]?.jsonArray?.map { it.jsonPrimitive.content })
                    assertEquals(70, menu["window_id"]?.jsonPrimitive?.int)
                    act(ComputerAction(ComputerActionKind.ClipboardWrite, text = "hello"))
                    assertEquals("hello", calls.last { it.first == "clipboard_write" }.second["text"]?.jsonPrimitive?.content)
                    act(ComputerAction(ComputerActionKind.SetWindowFrame, window = 70, x = -100, y = 20, width = 500, height = 400))
                    val frame = calls.last { it.first == "set_window_frame" }.second
                    assertEquals(listOf(7, 70, -100, 20, 500, 400), listOf("pid", "window_id", "x", "y", "width", "height").map { frame[it]?.jsonPrimitive?.int })
                    act(ComputerAction(ComputerActionKind.KillApp, app = "com.apple.Notes"), app = null)
                    assertEquals(8, calls.last { it.first == "kill_app" }.second["pid"]?.jsonPrimitive?.int)
                }
            }
        }

        test("elements only capture does not request a screenshot", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    computer.perform(ComputerRequest())
                    calls.clear()
                    val screen = computer.perform(ComputerRequest(screenshot = false)).screen!!
                    assertNull(screen.screenshot)
                    assertTrue(calls.none { it.first == "get_desktop_state" })
                    assertEquals(500 to 250, screen.width to screen.height)
                    assertEquals(60, screen.elements.single().x)
                }
            }
        }

        test("says how to install the driver when it is missing", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val missing = DesktopComputer(connect = null)
                    assertFalse(missing.ready)
                    assertEquals(DeviceToolStatus.Unavailable, missing.perform(ComputerRequest()).status)
                }
            }
        }

        test("captures the desktop with the frontmost windows elements in screenshot pixels", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val screen = computer.perform(ComputerRequest()).screen!!
                    assertEquals(500 to 250, screen.width to screen.height)
                    assertEquals("Calculator", screen.app)
                    assertNotNull(screen.platform)
                    val seven = screen.elements.single()
                    // Window at (100, 50) points, element at (20, 40): half-size screenshot.
                    assertEquals(listOf(60, 45, 20, 10), listOf(seven.x, seven.y, seven.width, seven.height))
                    assertTrue(seven.clickable)
                    assertNotNull(screen.screenshot)
                    assertEquals(7L, calls.first { it.first == "get_window_state" }.second["pid"]?.jsonPrimitive?.long)
                }
            }
        }

        test("taps elements by token and points on the desktop", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val capture = computer.perform(ComputerRequest()).screen!!.capture
                    computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Tap, element = 1), capture))
                    assertEquals("t7", calls.last { it.first == "click" }.second["element_token"]?.jsonPrimitive?.content)
                    computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Tap, x = 10, y = 20)))
                    val click = calls.last { it.first == "click" }.second
                    assertEquals("desktop", click["target"]?.jsonObject?.get("kind")?.jsonPrimitive?.content)
                    assertEquals(10, click["x"]?.jsonPrimitive?.int)
                    computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Key, key = "cmd+c")))
                    assertEquals(listOf("cmd", "c"), calls.last { it.first == "hotkey" }.second["keys"]?.jsonArray?.map { it.jsonPrimitive.content })
                    assertEquals(DeviceToolStatus.Denied, computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Tap, element = 1), "old")).status)
                }
            }
        }

        test("live view frames skip the accessibility tree", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val screen = computer.perform(ComputerRequest(elements = false)).screen!!
                    assertTrue(screen.elements.isEmpty())
                    assertTrue(calls.none { it.first == "get_window_state" })
                }
            }
        }

        test("uses the installed drivers schema for capture and input", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    legacy = true
                    assertEquals(DeviceToolStatus.Ready, computer.perform(ComputerRequest()).status)
                    assertEquals(setOf("session"), calls.first { it.first == "get_desktop_state" }.second.keys)
                    assertTrue(calls.first { it.first == "list_apps" }.second.isEmpty())
                    computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Tap, x = 100, y = 50)))
                    assertEquals("desktop", calls.last { it.first == "click" }.second["scope"]?.jsonPrimitive?.content)
                    computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Key, key = "cmd+c")))
                    assertEquals(7L, calls.last { it.first == "hotkey" }.second["pid"]?.jsonPrimitive?.long)
                    computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Swipe, x = 100, y = 50, toX = 125, toY = 75)))
                    val drag = calls.last { it.first == "drag" }.second
                    assertEquals(70L, drag["window_id"]?.jsonPrimitive?.long)
                    assertEquals(listOf(50, 25, 75, 50), listOf("from_x", "from_y", "to_x", "to_y").map { drag[it]?.jsonPrimitive?.int })
                    computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Scroll, x = 100, y = 50)))
                    assertEquals(50, calls.last { it.first == "scroll" }.second["x"]?.jsonPrimitive?.int)
                }
            }
        }

        test("capture failures are reported instead of returning an empty screen", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    captureError = "Display is locked"
                    val result = computer.perform(ComputerRequest())
                    assertEquals(DeviceToolStatus.Unavailable, result.status)
                    assertContains(result.message.orEmpty(), "Display is locked")
                    assertNull(result.screen)
                }
            }
        }

        test("refuses when another app came forward since the approval", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val result = computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Tap, x = 1, y = 1), app = "Notes"))
                    assertEquals(DeviceToolStatus.Denied, result.status)
                    assertTrue(calls.none { it.first == "click" })
                }
            }
        }

        test("points must land in the approved app and typing needs an element", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    computer.perform(ComputerRequest())
                    // Calculator spans (100, 50) to (300, 350) points; screenshots are half size.
                    assertEquals(DeviceToolStatus.Ready, computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Tap, x = 100, y = 50), app = "Calculator")).status)
                    assertEquals(DeviceToolStatus.Denied, computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Tap, x = 10, y = 10), app = "Calculator")).status)
                    assertEquals(DeviceToolStatus.Denied, computer.perform(ComputerRequest(ComputerAction(ComputerActionKind.Type, text = "hi"), app = "Calculator")).status)
                    assertTrue(calls.none { it.first == "type_text" })
                }
            }
        }
    }
}
