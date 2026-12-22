package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessToolCategory
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun patch(vararg lines: String) = (listOf("*** Begin Patch") + lines + "*** End Patch").joinToString("\n")

private fun input(key: String, value: String): JsonObject = buildJsonObject { put(key, value) }

val CodexToolsTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a shell call is an Execute call with its exact command and the whole input") {
        val input = buildJsonObject { put("command", "ls  -la \"x y\""); put("workdir", "/work") }
        val call = nativeCall("Bash", input)
        assertEquals("ls  -la \"x y\"", call.call.command)
        assertTrue(call.call.executes)
        assertEquals(HarnessToolCategory.Execute, call.call.native!!.category)
        assertEquals("tool:codex/default/Bash", call.call.native!!.identity.key)
        assertEquals(input, call.call.native!!.arguments)
    }

    test("a patch is an Edit call listing every path it adds, updates, deletes or moves to") {
        val text = patch(
            "*** Add File: new.txt", "+one",
            "*** Update File: old.txt", "*** Move to: moved/old.txt", "@@", "-a", "+b",
            "*** Delete File: gone.txt",
            "*** Update File: same.txt", "@@ -1 +1 @@", " ctx", "+*** Add File: not-a-header", "*** End of File",
        )
        val call = nativeCall("apply_patch", input("command", text))
        assertEquals(listOf("new.txt", "old.txt", "moved/old.txt", "gone.txt", "same.txt"), call.paths)
        assertEquals(HarnessToolCategory.Edit, call.call.native!!.category)
        assertEquals(call.paths, call.call.native!!.paths)
        assertNull(call.call.native!!.path)
        assertTrue(!call.call.executes && call.call.command == null)
        assertEquals("tool:codex/default/apply_patch", call.call.native!!.identity.key)
    }

    test("a malformed patch is refused") {
        val bad = listOf(
            "", "*** Begin Patch\n*** End Patch", patch("*** Add File: "), patch("*** Add File: a\u0000b"), patch("*** Frobnicate File: a"),
            patch("*** Delete File: a", "*** Move to: b"), "*** Add File: a\n*** End Patch", "*** Begin Patch\n*** Add File: a", patch("+nothing"),
            patch(*Array(101) { "*** Add File: f$it" }), "x".repeat(1_000_001),
        )
        for (text in bad) assertFailsWith<CodexToolRefused>(text.take(40)) { nativeCall("apply_patch", input("command", text)) }
        assertFailsWith<CodexToolRefused> { nativeCall("apply_patch", buildJsonObject { }) }
        assertFailsWith<CodexToolRefused> { nativeCall("Bash", input("command", "  ")) }
        assertFailsWith<CodexToolRefused> { nativeCall("Bash", buildJsonObject { put("cmd", "ls") }) }
    }

    test("every other tool is refused, known or not") {
        for (name in listOf("update_plan", "view_image", "write_stdin", "spawn_agent", "web_search", "mcp__kinuvo__probe", "mcp__other__x", "Read", "", "unknown")) {
            assertFailsWith<CodexToolRefused>(name) { nativeCall(name, buildJsonObject { }) }
        }
    }

    test("an approval shows the exact command, or every patch path up to a bound") {
        assertEquals("rm -rf x y", describe(nativeCall("Bash", input("command", "rm -rf\u0000x y"))))
        val many = nativeCall("apply_patch", input("command", patch(*Array(20) { "*** Add File: f$it" })))
        val text = describe(many)
        assertTrue(text.startsWith("Edit f0, f1") && text.endsWith("and 8 more"), text)
    }
}
