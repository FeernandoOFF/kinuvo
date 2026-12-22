package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.assertEquals

private fun command(decisions: List<kotlinx.serialization.json.JsonElement>?) = CommandApprovalRequest("t", "u", "i1", availableDecisions = decisions)

val CodexRequestsTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("every approval is refused and reported, using only a decision Codex offers") {
        val denied = mutableListOf<String>()
        val requests = CodexRequests { denied += it }
        assertEquals(ApprovalDecision.Decline, requests.commandApproval(command(null)))
        assertEquals(ApprovalDecision.Decline, requests.commandApproval(command(listOf(JsonPrimitive("accept"), JsonPrimitive("decline"), JsonPrimitive("cancel")))))
        assertEquals(ApprovalDecision.Cancel, requests.commandApproval(command(listOf(JsonPrimitive("accept"), buildJsonObject { }, JsonPrimitive("cancel")))))
        assertEquals(ApprovalDecision.Decline, requests.fileChangeApproval(FileChangeApprovalRequest("t", "u", "f1", grantRoot = "/work")))
        assertEquals(listOf("i1", "i1", "i1", "f1"), denied)
    }
}
