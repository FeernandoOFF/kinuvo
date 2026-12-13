package kinuvo.harness.acp

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessToolCall
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.PendingInteraction
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertNull

val AcpCommandLineTest by testSuite {
    for ((argv, line) in listOf(
        listOf("bash", "-lc", "git push origin main") to "git push origin main",
        listOf("bash", "-lc", "git push origin main", "shell") to "git push origin main",
        listOf("bash", "-l", "-c", "git push origin main") to "git push origin main",
        listOf("/bin/zsh", "--login", "-c", "git push origin main") to "git push origin main",
        listOf("sh", "-ec", "--", "git push origin main") to "git push origin main",
        listOf("env", "bash", "-c", "git push origin main") to "git push origin main",
        listOf("git", "push", "origin", "main") to "git push origin main",
        listOf("git", "commit", "-m", "it's done") to "git commit -m 'it'\\''s done'",
    )) test("decodes $argv") { assertEquals(line, commandLine(argv)) }

    for (argv in listOf(
        listOf("bash", "-c", "\"$0\" push origin main", "git"),
        listOf("bash", "-c", "g\$1 push", "shell", "it"),
        listOf("bash", "-o", "pipefail", "-c", "git push origin main"),
        listOf("bash", "script.sh"),
        listOf("bash", "-l"),
        listOf("fish", "-c", "git push origin main"),
        listOf("sudo", "bash", "-c", "git push origin main"),
        listOf("env", "-i", "bash", "-c", "git push origin main"),
        listOf("xargs", "sh", "-c", "git push origin main"),
        listOf("cmd.exe", "/c", "git push origin main"),
        listOf("CMD.EXE", "/c", "git push origin main"),
        listOf("PowerShell.exe", "-Command", "git push origin main"),
        listOf("sudo", "BASH", "-c", "git push origin main"),
        listOf("C:\\Windows\\System32\\cmd.exe", "/c", "git push origin main"),
        listOf("powershell.exe", "-Command", "git push origin main"),
        listOf("pwsh", "-c", "git push origin main"),
        listOf("bash.exe", "-o", "x", "-c", "git push origin main"),
        emptyList(),
    )) test("refuses to guess $argv") { assertNull(commandLine(argv)) }

    test("an execute call without a decodable command still executes") {
        val prompt = AcpPrompt(PendingInteraction.HarnessApproval(InteractionId("i"), "Run", null, emptyList()))
        fun call(json: String) = harnessCall(ProtocolJson.parseToJsonElement(json).jsonObject, prompt)
        assertEquals(HarnessToolCall("Run", null, executes = true), call("""{"subject":{"type":"tool_call","toolCall":{"kind":"execute","rawInput":{}}}}"""))
        assertEquals(HarnessToolCall("Run", null, executes = true), call("""{"subject":{"type":"tool_call","toolCall":{"rawInput":{"command":["fish","-c","x"]}}}}"""))
        assertEquals(HarnessToolCall("Run", "ls"), call("""{"subject":{"type":"command","command":"ls"}}"""))
        assertEquals(HarnessToolCall("Run"), call("""{"subject":{"type":"tool_call","toolCall":{"kind":"edit","rawInput":{"path":"a"}}}}"""))
    }

    test("an input shaped like a command executes whatever its kind") {
        val prompt = AcpPrompt(PendingInteraction.HarnessApproval(InteractionId("i"), "Run", null, emptyList()))
        fun call(json: String, reported: String? = null) =
            harnessCall(ProtocolJson.parseToJsonElement(json).jsonObject, prompt, reported?.let { ProtocolJson.parseToJsonElement(it).jsonObject })
        assertEquals(HarnessToolCall("Run", "git push origin main"), call("""{"toolCall":{"toolCallId":"t1","rawInput":{"cmd":"git push origin main"}}}"""))
        assertEquals(HarnessToolCall("Run", "git push origin main"), call("""{"toolCall":{"toolCallId":"t1","rawInput":{"cmd":["bash","-lc","git push origin main"]}}}"""))
        assertEquals(HarnessToolCall("Run", "git push origin main"), call("""{"toolCall":{"toolCallId":"t1","rawInput":["git","push","origin","main"]}}"""))
        assertEquals(HarnessToolCall("Run", null, executes = true), call("""{"toolCall":{"toolCallId":"t1","rawInput":{"cmd":5}}}"""))
        assertEquals(HarnessToolCall("Run", null, executes = true), call("""{"toolCall":{"toolCallId":"t1","rawInput":["cmd.exe","/c","git push"]}}"""))
        assertEquals(HarnessToolCall("Run", null, executes = true), call("""{"toolCall":{"toolCallId":"t1"}}""", """{"kind":"execute"}"""))
        assertEquals(HarnessToolCall("Run", "git push origin main"), call("""{"toolCall":{"toolCallId":"t1"}}""", """{"kind":"other","rawInput":{"command":"git push origin main"}}"""))
        assertEquals(HarnessToolCall("Run"), call("""{"toolCall":{"toolCallId":"t1","rawInput":{"path":"a"}}}""", """{"kind":"edit"}"""))
    }
}
