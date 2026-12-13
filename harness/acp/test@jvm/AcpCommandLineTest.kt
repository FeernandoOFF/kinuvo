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
}
