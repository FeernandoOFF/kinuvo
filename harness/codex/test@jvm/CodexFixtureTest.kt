package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Replays a recording: every server frame through [decodeFrame], its results typed by the client request they answer. */
private class Replay(name: String) {
    val frames = fixture(name)
    val methods = mutableMapOf<Long, String>()
    val results = mutableMapOf<String, JsonObject>()
    val notifications = mutableListOf<CodexNotification>()
    val unknown = mutableSetOf<String>()
    val serverRequests = mutableListOf<IncomingFrame.Request>()

    init {
        for ((fromServer, line) in frames) {
            if (!fromServer) {
                val sent = json(line)
                val id = sent["id"]?.jsonPrimitive?.content?.toLong()
                val method = sent["method"]?.jsonPrimitive?.content
                if (id != null && method != null) methods[id] = method
                continue
            }
            when (val frame = decodeFrame(line)) {
                is IncomingFrame.Response -> results[methods.getValue((frame.id as RpcId.Num).value)] = frame.result.getOrThrow().jsonObject
                is IncomingFrame.Notification -> decodeNotification(frame.method, frame.params)?.let(notifications::add) ?: unknown.add(frame.method)
                is IncomingFrame.Request -> serverRequests += frame
                IncomingFrame.Ignored -> Unit
            }
        }
    }

    fun <T> result(method: String, serializer: kotlinx.serialization.KSerializer<T>) = CodexJson.decodeFromJsonElement(serializer, results.getValue(method))
}

val CodexFixtureTest by testSuite {
    test("the preflight recording decodes: version, sign-in, config, requirements") {
        val replay = Replay("preflight")
        assertEquals(CodexVersion(0, 178, 0), replay.result("initialize", InitializeResponse.serializer()).version)
        val account = replay.result("account/read", AccountReadResponse.serializer())
        assertEquals("chatgpt", account.account?.type)
        assertTrue(!account.needsSignIn)
        val config = replay.result("config/read", ConfigReadResponse.serializer())
        assertEquals("disabled", config.config["web_search"]?.jsonPrimitive?.content)
        assertTrue(config.config.getValue("mcp_servers").jsonObject.isEmpty())
        assertNull(replay.result("configRequirements/read", ConfigRequirementsResponse.serializer()).requirements)
        assertTrue("configWarning" in replay.unknown && replay.notifications.isEmpty())
    }

    test("the approval recording decodes: a command approval with id 0, one turn, resume") {
        val replay = Replay("untrusted-read-and-resume")
        val request = replay.serverRequests.single()
        assertEquals(RpcId.Num(0), request.id)
        val approval = assertIs<CodexServerRequest.CommandApproval>(decodeServerRequest(request.method, request.params)).value
        assertEquals("/bin/zsh -c 'cat fixture.txt'", approval.command)
        assertEquals("local", approval.environmentId)
        assertEquals(3, approval.availableDecisions?.size)

        val started = replay.notifications.filterIsInstance<CodexNotification.ItemStarted>().map { it.value.item.type }
        assertEquals(listOf("userMessage", "reasoning", "commandExecution", "agentMessage"), started)
        val command = replay.notifications.filterIsInstance<CodexNotification.ItemCompleted>().map { it.value.item }.single { it.type == "commandExecution" }
        assertEquals("declined", command.status)
        val text = replay.notifications.filterIsInstance<CodexNotification.AgentMessageDelta>().joinToString("") { it.value.delta }
        assertTrue(text.isNotEmpty())
        val completed = replay.notifications.filterIsInstance<CodexNotification.TurnCompleted>().single().value.turn
        assertEquals("completed", completed.status)
        assertEquals(completed.id, replay.result("turn/start", TurnStartResponse.serializer()).turn.id)
        assertTrue(replay.notifications.any { it is CodexNotification.TokenUsageUpdated })

        val resumed = replay.result("thread/resume", ThreadResponse.serializer())
        assertEquals(replay.notifications.filterIsInstance<CodexNotification.TurnStarted>().single().value.threadId, resumed.thread.id)
        assertEquals("user", resumed.approvalsReviewer)
        assertNotNull(resumed.sandbox)
    }

    test("the hook recording decodes: a trusted blocking hook, the effective thread settings, a blocked turn") {
        val replay = Replay("pretooluse-deny")
        val hook = replay.result("hooks/list", HooksListResponse.serializer()).data.single().hooks.single()
        assertEquals("preToolUse", hook.eventName)
        assertTrue(hook.enabled && !hook.isManaged && !hook.isAsync)
        assertEquals("trusted", hook.trustStatus)
        assertTrue(hook.currentHash!!.startsWith("sha256:"))

        val thread = replay.result("thread/start", ThreadResponse.serializer())
        assertEquals("on-request", thread.approvalPolicy?.jsonPrimitive?.content)
        assertEquals("dangerFullAccess", thread.sandbox?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertEquals(emptyList(), thread.instructionSources)
        assertTrue(replay.unknown.containsAll(listOf("hook/started", "hook/completed", "thread/settings/updated")))
        assertEquals("completed", replay.notifications.filterIsInstance<CodexNotification.TurnCompleted>().single().value.turn.status)
    }
}
