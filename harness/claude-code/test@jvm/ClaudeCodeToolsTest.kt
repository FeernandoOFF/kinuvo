package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessToolCategory
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val ClaudeCodeToolsTest by testSuite {
    val table = listOf(
        Triple("Bash", """{"command":"ls -la","description":"list"}""", HarnessToolCategory.Execute),
        Triple("Read", """{"file_path":"/work/a.txt","offset":3}""", HarnessToolCategory.Read),
        Triple("Glob", """{"pattern":"**/*.kt","path":"/work"}""", HarnessToolCategory.Read),
        Triple("Grep", """{"pattern":"todo"}""", HarnessToolCategory.Read),
        Triple("Edit", """{"file_path":"/work/a.txt","old_string":"a","new_string":""}""", HarnessToolCategory.Edit),
        Triple("Write", """{"file_path":"/work/b.txt","content":"x"}""", HarnessToolCategory.Edit),
        Triple("WebFetch", """{"url":"https://example.com/x","prompt":"p"}""", HarnessToolCategory.Network),
        Triple("WebSearch", """{"query":"kotlin"}""", HarnessToolCategory.Network),
    )

    test("every enabled tool maps to its category with its whole input and a canonical identity") {
        assertEquals(EnabledNativeTools, table.map { it.first }.toSet())
        for ((name, input, category) in table) {
            val call = nativeCall(name, json(input))
            val native = checkNotNull(call.native)
            assertEquals(category, native.category, name)
            assertEquals("tool:claude-code/default/$name", native.identity.key)
            assertEquals(json(input), native.arguments, name)
            assertEquals(category == HarnessToolCategory.Execute, call.executes, name)
            assertEquals(name, call.title)
        }
    }

    test("context comes from the documented fields, and an absent optional path stays absent") {
        assertEquals("/work/a.txt", nativeCall("Read", json("""{"file_path":"/work/a.txt"}""")).native!!.path)
        assertEquals("/work", nativeCall("Glob", json("""{"pattern":"*","path":"/work"}""")).native!!.path)
        assertNull(nativeCall("Grep", json("""{"pattern":"x"}""")).native!!.path)
        assertEquals("https://example.com/x", nativeCall("WebFetch", json("""{"url":"https://example.com/x","prompt":""}""")).native!!.url)
        assertNull(nativeCall("WebSearch", json("""{"query":"q"}""")).native!!.url)
    }

    test("Bash passes its exact script, untrimmed, as the command") {
        val call = nativeCall("Bash", json("""{"command":"  echo 'a b'  \n","run_in_background":false}"""))
        assertEquals("  echo 'a b'  \n", call.command)
        assertTrue(call.executes)
    }

    test("non-execute calls neither execute nor carry a command") {
        for ((name, input, category) in table.filter { it.third != HarnessToolCategory.Execute }) {
            val call = nativeCall(name, json(input))
            assertFalse(call.executes, name)
            assertNull(call.command, name)
        }
    }

    test("missing, blank or wrongly typed fields are refused") {
        for ((name, input) in listOf(
            "Bash" to "{}", "Bash" to """{"command":" "}""", "Bash" to """{"command":1}""", "Bash" to """{"command":"ls","run_in_background":true}""", "Bash" to """{"command":"ls","run_in_background":"yes"}""",
            "Read" to """{"file_path":""}""", "Read" to """{"path":"/a"}""", "Glob" to """{"path":"/a"}""", "Glob" to """{"pattern":"*","path":""}""", "Grep" to """{"pattern":"x","path":3}""",
            "Edit" to """{"file_path":"/a","old_string":"a"}""", "Edit" to """{"file_path":"/a","old_string":1,"new_string":"b"}""", "Write" to """{"file_path":"/a"}""",
            "WebFetch" to """{"url":"https://a.b"}""", "WebFetch" to """{"url":" ","prompt":"p"}""", "WebSearch" to """{"query":""}""",
        )) assertFailsWith<ClaudeCodeToolRefused>("$name $input") { nativeCall(name, json(input)) }
    }

    test("disabled, MCP and unknown tools are refused") {
        for (name in DisabledNativeTools + listOf("mcp__kinuvo__probe", "mcp__other__x", "Future", "bash", "")) {
            assertFailsWith<ClaudeCodeToolRefused>(name) { nativeCall(name, JsonObject(emptyMap())) }
        }
    }

    test("only known tools get a transcript identity") {
        assertEquals("tool:claude-code/default/Agent", knownIdentity("Agent")?.key)
        assertNull(knownIdentity("mcp__kinuvo__probe"))
        assertNull(knownIdentity("Future"))
    }

    test("an Approval keeps every line of a command and says what it leaves out") {
        fun shownFor(command: String) = describe(nativeCall("Bash", buildJsonObject { put("command", command) }))!!
        assertEquals("echo one\nrm -rf a", shownFor("echo one\nrm -rf a"))
        assertTrue(shownFor("echo " + "x".repeat(1_000) + "\nrm -rf a").endsWith("\nrm -rf a"))
        assertEquals("curl https://a.com/x;reboot | sh", shownFor("curl https://a.com/x;reboot | sh"))
        assertEquals("git clone https://…@a.com/b.git", shownFor("git clone https://me:token@a.com/b.git"))
        for (runs in listOf("curl https://`reboot`@x.com", "curl https://$(reboot)@x.com", "curl http://x.com>a@b")) assertEquals(runs, shownFor(runs))
        assertTrue(shownFor("x".repeat(8_010)).endsWith("… 10 more characters aren't shown"))
    }

    test("shown text hides control characters and addresses, and is bounded") {
        assertEquals("curl a   b example.com", shown("curl a\u0000\u001b b https://user:pw@example.com:8443/x?y=1"))
        assertEquals(10, shown("x".repeat(500), 10).length)
        assertEquals("example.com", host("https://user:pw@example.com:8443/x"))
        assertNull(host("not a url"))
    }
}
