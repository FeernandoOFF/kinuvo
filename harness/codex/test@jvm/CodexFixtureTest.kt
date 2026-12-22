package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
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

    test("the nested patch recording: Codex approves a patch applied from a shell command under the shell call's id, which the patch's own hook names as its parent") {
        val replay = Replay("live-nested-patch")
        val hooks = replay.frames.filter { !it.fromServer }.map { json(it.line) }
        val shell = hooks.first { it["tool_name"]?.jsonPrimitive?.content == "Bash" }
        val patch = hooks.first { it["tool_name"]?.jsonPrimitive?.content == "apply_patch" }
        val shellId = shell["tool_use_id"]!!.jsonPrimitive.content
        assertEquals(shellId, patch["parent_tool_use_id"]!!.jsonPrimitive.content)
        assertTrue(patch["tool_use_id"]!!.jsonPrimitive.content != shellId)
        val approval = assertIs<CodexServerRequest.FileChangeApproval>(decodeServerRequest(replay.serverRequests.single().method, replay.serverRequests.single().params)).value
        assertEquals(shellId, approval.itemId)
        assertEquals(shellId, replay.notifications.filterIsInstance<CodexNotification.ItemStarted>().map { it.value.item }.single { it.type == "fileChange" }.id)
    }

    test("the MCP recording: the hook names the tool as Codex sanitized it, and its id is the mcpToolCall item's id") {
        val replay = Replay("live-mcp")
        val hooks = replay.frames.filter { !it.fromServer }.map { json(it.line) }
        assertEquals(listOf("mcp__kinuvo__marker", "mcp__kinuvo__odd_name_v2", "mcp__kinuvo__odd_name_v2"), hooks.map { it["tool_name"]!!.jsonPrimitive.content })
        val calls = replay.notifications.filterIsInstance<CodexNotification.ItemStarted>().map { it.value.item }.filter { it.type == "mcpToolCall" }
        assertEquals(hooks.map { it["tool_use_id"]!!.jsonPrimitive.content }, calls.map { it.id })
        assertEquals(listOf("marker", "odd.name v2", "odd.name v2"), calls.map { it.tool })
        assertTrue(calls.all { it.server == KINUVO_MCP })
        assertEquals(hooks.map { it["tool_name"]!!.jsonPrimitive.content.removePrefix(KINUVO_PREFIX) }, calls.map { callableName(it.tool.orEmpty()) })
    }

    test("the resume recording: the stale usage Codex reports for the previous turn before a resumed one starts does not lose the run") {
        val replay = Replay("live-resume")
        val resumed = replay.notifications.dropWhile { it !is CodexNotification.TurnCompleted }.drop(1)
        val turn = resumed.filterIsInstance<CodexNotification.TurnStarted>().single().value
        val reducer = CodexReducer("g1").also { it.thread(turn.threadId) }
        val effects = reducer.reserve(RunId("r1")) + run { reducer.requested(); reducer.accepted(turn.turn.id) } + resumed.flatMap { reducer.receive(it) }
        val events = effects.filterIsInstance<CodexEffect.Emit>().map { it.event }
        assertTrue(events.none { it is HarnessEvent.Lost })
        assertEquals(RunEndOutcome.Completed, events.filterIsInstance<HarnessEvent.TurnTerminal>().single().outcome)
        assertTrue(resumed.first() is CodexNotification.TokenUsageUpdated)
    }
}
