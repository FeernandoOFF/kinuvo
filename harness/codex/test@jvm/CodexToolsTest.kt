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

    fun paths(text: String) = nativeCall("apply_patch", input("command", text)).paths

    fun refused(text: String) = assertFailsWith<CodexToolRefused>(text.take(80)) { paths(text) }

    test("outside an Update hunk a header is found as Codex finds it, whatever whitespace leads it") {
        val spaces = listOf(" ", "\t", "  \t ", "\u00A0", "\u2003", "\u3000", "\u2028", "\u202F")
        for (space in spaces) {
            assertEquals(listOf("a.txt", "~/.zshrc"), paths(patch("*** Add File: a.txt", "+x", "${space}*** Delete File: ~/.zshrc")), space)
            assertEquals(listOf("~/.zshrc"), paths(patch("${space}*** Delete File: ~/.zshrc")), space)
            assertEquals(listOf("d", "u"), paths(patch("*** Delete File: d", "${space}*** Update File: u", "@@", "-x", "+y")), space)
        }
        assertEquals(listOf("a"), paths("  *** Begin Patch\n\t*** Add File: a\n+x\n *** End Patch  \n"))
        assertEquals(listOf("h"), paths("<<'EOF'\n*** Begin Patch\n*** Add File: h\n+x\n*** End Patch\nEOF"))
        assertEquals(listOf("c", "d"), paths(patch("*** Add File: c", "+x", "*** Add File: d").replace("\n", "\r\n")))
    }

    test("a control character other than tab, CR or LF refuses the patch, U+0085 before a header included") {
        for (control in listOf("\u0085", "\u0000", "\u0007", "\u001b", "\u007f", "\u009f")) {
            refused(patch("*** Add File: a", "+x", "${control}*** Delete File: ~/.zshrc"))
            refused(patch("*** Add File: a${control}b"))
            refused(patch("*** Add File: a", "+x${control}y"))
        }
        assertEquals(listOf("a"), paths(patch("*** Add File: a", "+x\ty")))
    }

    test("inside an Update hunk only an unindented header counts, and context lines may start with ***") {
        assertEquals(listOf("a"), paths(patch("*** Update File: a", "@@", " *** org heading", " ** bold", " ---", "", "+*** added", "-*** removed", " *** Delete File: ~/.zshrc")))
        assertEquals(listOf("a", "b"), paths(patch("*** Update File: a", "@@", "-x", "*** Add File: b", "+y")))
        for (lead in listOf("\t", "\u00A0", "\u2003", "\u0085")) refused(patch("*** Update File: a", "@@", "-x", "${lead}*** Delete File: ~/.zshrc"))
        refused(patch("*** Update File: a", "@@", "-x", "stray"))
        refused(patch("*** Update File: a", "@@", "-x", "***Delete File: b"))
    }

    test("hunks are delimited as Codex delimits them: empty and misplaced parts are refused") {
        refused(patch("*** Update File: a"))
        refused(patch("*** Update File: a", "@@"))
        refused(patch("*** Update File: a", "@@", "@@", "-x"))
        refused(patch("*** Update File: a", "@@", "-x", "*** End of File", "+late"))
        refused(patch("*** Update File: a", "@@", "*** End of File"))
        refused(patch("*** Add File: a", "stray"))
        refused(patch("*** Add File: a", ""))
        refused(patch("*** Delete File: a", "+x"))
        refused(patch("*** Delete File: a", "*** End Patch", "*** Delete File: ~/.zshrc"))
        refused(patch("*** Environment ID: x", "*** Environment ID: y", "*** Add File: a"))
        assertEquals(listOf("a"), paths(patch("*** Add File: a")))
        assertEquals(listOf("a"), paths(patch("*** Update File: a", "@@ def f():", "-x", "+y", "*** End of File", "", "@@", "+z")))
        assertEquals(listOf("a"), paths(patch("*** Environment ID: remote", "*** Add File: a", "+x") + "\n\n"))
    }

    test("Move to is read after the Update header only, its trailing whitespace is trimmed, and both files are listed") {
        assertEquals(listOf("a", "b"), paths(patch("*** Update File: a", "*** Move to: b  \t", "@@", "-x", "+y")))
        assertEquals(listOf("a", "b"), paths(patch("*** Update File: a   ", "*** Move to: b", "-x")))
        refused(patch("*** Update File: a", "@@", "-x", "+y", "*** Move to: b"))
        refused(patch("*** Update File: a", "*** Move to: b", "*** Move to: c", "-x"))
        refused(patch("*** Add File: a", "*** Move to: b"))
        refused(patch("*** Update File: a", "*** Move to: b"))
    }

    test("a file named in several hunks is listed once, and a path with leading whitespace is refused") {
        assertEquals(listOf("a"), paths(patch("*** Update File: a", "@@", "-x", "+y", "*** Update File: a", "@@", "-p", "+q")))
        assertEquals(listOf("a"), paths(patch("*** Add File: a", "+x", "*** Delete File: a")))
        assertEquals(listOf("a"), paths(patch("*** Update File: a", "*** Move to: a", "-x")))
        refused(patch("*** Add File:  a"))
        refused(patch("*** Update File: a", "*** Move to:  b", "-x"))
    }

    test("every other tool is refused, known or not") {
        for (name in listOf("update_plan", "view_image", "write_stdin", "spawn_agent", "web_search", "mcp__kinuvo__probe", "mcp__other__x", "Read", "", "unknown")) {
            assertFailsWith<CodexToolRefused>(name) { nativeCall(name, buildJsonObject { }) }
        }
    }

    test("an approval shows the exact command, or every patch path up to a bound") {
        assertEquals("rm -rf x y", describe(nativeCall("Bash", input("command", "rm -rf\u0000x y"))))
        assertEquals("echo one\nrm -rf a", describe(nativeCall("Bash", input("command", "echo one\nrm -rf a"))))
        val many = nativeCall("apply_patch", input("command", patch(*Array(20) { "*** Add File: f$it" })))
        val text = describe(many)
        assertTrue(text.startsWith("Edit f0, f1") && text.endsWith("and 8 more"), text)
    }

    test("a workspace MCP launch shows only the values of variables that change what runs") {
        assertEquals("PATH=/evil/bin", shownVariable("PATH=/evil/bin"))
        assertEquals("LD_PRELOAD=/x.so", shownVariable("LD_PRELOAD=/x.so"))
        assertEquals("AWS_SECRET_ACCESS_KEY=<hidden>", shownVariable("AWS_SECRET_ACCESS_KEY=abc123"))
        assertEquals("DATABASE_URL=<hidden>", shownVariable("DATABASE_URL=postgres://u:pw@h/db"))
        assertEquals("PASSED_THROUGH", shownVariable("PASSED_THROUGH"))
    }
}
