package kinuvo.server.jvm

import kinuvo.protocol.screen.ScreenOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kotlin.time.Duration.Companion.seconds
import kinuvo.testing.harness.awaitValue
import kinuvo.testing.harness.awaitCondition
import kinuvo.server.screens.*
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.browser.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.io.files.Path
import kotlin.test.*

private class ExternalServerTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val ExternalServerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ExternalServerTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("production ACP refuses unproven admission and Remote needs a confirmed link") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-unproven-harnesses").toFile()
                val server = JvmServerHost(JvmAgentRuntime(home = Path(dir.path)))
                var client: KinuvoClient? = null
                try {
                    val port = server.start("127.0.0.1", 0, schedule = false)
                    val connected = KinuvoClient("http://127.0.0.1:$port", "manager", token = server.auth.sessionToken())
                    client = connected
                    connected.connect()
                    for ((name, connection) in listOf("acp" to ExecutionConnection.Acp(listOf("must-not-launch")), "remote" to ExecutionConnection.Remote("must-not-connect"))) {
                        val agent = AgentId(name)
                        connected.call(ExecutionOperations.SaveConnection, HarnessConnection(name, name, connection))
                        connected.call(ExecutionOperations.SaveAgent, AgentRegistration(agent, name, name, cwd = dir.path, remoteAgentId = "source"))
                        assertFails { connected.call(SessionOperations.Create, AgentRef(agent)) }
                        val entries = server.harness.store.sessions(agent).flatMap { session -> server.harness.store.entries(agent, session.id) }
                        // Remote's gates hold once the remote Server confirms the ceiling, so a missing link fails at connect instead.
                        assertEquals(name == "acp", entries.filterIsInstance<SessionEntry.Notice>().any { notice -> notice.code == "policy_admission_refused" })
                    }
                } finally { client?.close(); server.stop() }
            }
        }

        test("a JVM Server advertises Claude Code and Codex and accepts their connections") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-claude-code-advertised").toFile()
                val server = JvmServerHost(JvmAgentRuntime(home = Path(dir.path)))
                var client: KinuvoClient? = null
                try {
                    val port = server.start("127.0.0.1", 0, schedule = false)
                    val connected = KinuvoClient("http://127.0.0.1:$port", "manager", token = server.auth.sessionToken())
                    client = connected
                    connected.connect()
                    val offered = connected.lastConnect?.capabilities
                    assertTrue(offered.offers(Integration.Harness, "claude-code"))
                    assertTrue(offered.offers(Integration.Harness, "codex"))
                    assertTrue(offered.offers(Integration.Harness, "acp"))
                    connected.call(ExecutionOperations.SaveConnection, HarnessConnection("claude", "Claude Code", ExecutionConnection.ClaudeCode()))
                    connected.call(ExecutionOperations.SaveConnection, HarnessConnection("codex", "Codex", ExecutionConnection.Codex()))
                    assertEquals(listOf("claude", "codex"), connected.call(ExecutionOperations.Catalog, Unit).connections.map { it.config.id })
                } finally { client?.close(); server.stop() }
            }
        }

        test("output image uses production storage and survives restart") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-acp-media").toFile()
                val script = dir.resolve("media.py")
                val image = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jP1sAAAAASUVORK5CYII="
                script.writeText("""
                    import sys,json
                    def emit(v): print(json.dumps(v),flush=True)
                    for line in sys.stdin:
                        r=json.loads(line); m=r.get('method')
                        if m=='initialize': emit({'jsonrpc':'2.0','id':r['id'],'result':{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'media','version':'1'},'capabilities':{'session':{}}}})
                        elif m=='session/new': emit({'jsonrpc':'2.0','id':r['id'],'result':{'sessionId':'media'}})
                        elif m=='session/prompt':
                            emit({'jsonrpc':'2.0','id':r['id'],'result':{'messageId':'accepted-media'}})
                            emit({'jsonrpc':'2.0','method':'session/update','params':{'sessionId':'media','update':{'sessionUpdate':'agent_message_chunk','messageId':'m','content':{'type':'image','mimeType':'image/png','data':'$image'}}}})
                            emit({'jsonrpc':'2.0','method':'session/update','params':{'sessionId':'media','update':{'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'}}})
                """.trimIndent())
                val server = JvmServerHost(JvmAgentRuntime(home = Path(dir.path)), externalHarness = ::toolFreeHarness)
                var client: KinuvoClient? = null
                try {
                    val port = server.start("127.0.0.1", 0, schedule = false)
                    val connected = KinuvoClient("http://127.0.0.1:$port", "manager", token = server.auth.sessionToken())
                    client = connected; connected.connect()
                    connected.call(ExecutionOperations.SaveConnection, HarnessConnection("media", "Media", ExecutionConnection.Acp(listOf("python3", script.path))))
                    connected.call(ExecutionOperations.SaveAgent, AgentRegistration(AgentId("media"), "Media", "media", cwd = dir.path))
                    val id = connected.call(SessionOperations.Create, AgentRef(AgentId("media"))).id
                    connected.call(ChatOperations.Send, SendParams(AgentId("media"), id, "image", submissionId = "image"))
                    val attachment = awaitValue("the image attachment") {
                        connected.call(SessionOperations.History, HistoryParams(AgentId("media"), id, 100)).map { it.entry }.filterIsInstance<SessionEntry.ToolResult>().flatMap { it.attachments }.singleOrNull()
                    }
                    assertEquals("image/png", attachment.mimeType)
                    assertEquals("Harness-output.png", attachment.name)
                    assertEquals(image, connected.call(AttachmentOperations.Get, AttachmentRef(attachment.id)).base64)
                    connected.close(); server.stop()
                    val restored = JvmAgentRuntime(home = Path(dir.path))
                    assertEquals(attachment, restored.store.entries(AgentId("media"), id).filterIsInstance<SessionEntry.ToolResult>().single().attachments.single())
                    assertEquals(image, restored.attachments.download(attachment.id).base64)
                } finally { client?.close(); server.stop(); dir.deleteRecursively() }
            }
        }

        test("external session survives client reconnect and catalog survives restart") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-external-server").toFile()
                val script = dir.resolve("agent.py")
                script.writeText("""
                    import sys,json
                    def emit(v): print(json.dumps(v),flush=True)
                    for line in sys.stdin:
                        r=json.loads(line); m=r.get('method')
                        if m=='initialize': emit({'jsonrpc':'2.0','id':r['id'],'result':{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'mock','version':'1'},'capabilities':{'session':{}}}})
                        elif m=='session/new': emit({'jsonrpc':'2.0','id':r['id'],'result':{'sessionId':'external'}})
                        elif m=='session/resume':
                            assert r['params']['sessionId']=='external'
                            emit({'jsonrpc':'2.0','id':r['id'],'result':{}})
                        elif m=='session/prompt':
                            emit({'jsonrpc':'2.0','id':r['id'],'result':{}})
                            text=r['params']['prompt'][0]['text']
                            if text=='permission': emit({'jsonrpc':'2.0','id':'p','method':'session/request_permission','params':{'sessionId':'external','title':'Run?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
                            if text=='question': emit({'jsonrpc':'2.0','id':'q','method':'elicitation/create','params':{'sessionId':'external','message':'Sign in','mode':'url','url':'https://example.test/sign-in','elicitationId':'login-1'}})
                        elif r.get('id') in ['p','q']: emit({'jsonrpc':'2.0','method':'session/update','params':{'sessionId':'external','update':{'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'}}})
                        elif m=='session/cancel': emit({'jsonrpc':'2.0','method':'session/update','params':{'sessionId':'external','update':{'sessionUpdate':'state_update','state':'idle','stopReason':'cancelled'}}})
                """.trimIndent())
                var server = JvmServerHost(JvmAgentRuntime(home = Path(dir.path)), externalHarness = ::toolFreeHarness)
                var client: KinuvoClient? = null
                try {
                    val port = server.start("127.0.0.1", 0, schedule = false)
                    val first = KinuvoClient("http://127.0.0.1:$port", "manager", pairingCode = server.auth.pairing(false, true)!!.code)
                    client = first
                    first.connect()
                    val token = requireNotNull(first.token)
                    val connection = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", script.path)))
                    first.call(ExecutionOperations.SaveConnection, connection)
                    first.call(ExecutionOperations.SaveAgent, AgentRegistration(AgentId("external"), "External", "mock", cwd = dir.path))
                    assertEquals(ExecutionKind.Acp, first.call(AgentOperations.List, Unit).first { it.id.value == "external" }.executionKind)
                    assertTrue(first.call(ExecutionOperations.CheckConnection, connection).readiness.online)
                    val id = first.call(SessionOperations.Create, AgentRef(AgentId("external"))).id
                    val owner = BrowserOwner(AgentId("external"))
                    assertTrue(first.call(BrowserOperations.Tabs, owner).isEmpty())
                    assertTrue(first.call(ScreenOperations.List, owner).isEmpty())
                    first.call(ExecutionOperations.SaveConnection, HarnessConnection("remote", "Remote", ExecutionConnection.Remote("other-server")))
                    val remote = BrowserOwner(AgentId("remote"))
                    first.call(ExecutionOperations.SaveAgent, AgentRegistration(remote.agentId, "Remote", "remote", remoteAgentId = "source"))
                    val browserError = assertFails { first.call(BrowserOperations.Tabs, remote) }
                    assertTrue(browserError.message.orEmpty().contains("managed by this Agent's harness"))
                    val screensError = assertFails { first.call(ScreenOperations.List, remote) }
                    assertTrue(screensError.message.orEmpty().contains("managed by this Agent's harness"))
                    first.call(ExecutionOperations.DeleteAgent, ExecutionRef(remote.agentId.value))
                    first.call(ChatOperations.Send, SendParams(AgentId("external"), id, "wait"))
                    first.close()
                    val second = KinuvoClient("http://127.0.0.1:$port", "manager", token = token)
                    client = second
                    second.connect()
                    assertEquals(ExecutionPhase.Running, second.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).phase)
                    second.call(SessionOperations.Subscribe, SubscribeParams(AgentId("external"), id))
                    assertEquals("wait", second.call(SessionOperations.History, HistoryParams(AgentId("external"), id, 100)).map { it.entry }.filterIsInstance<SessionEntry.UserMessage>().single().text)
                    assertFails { second.call(ExecutionOperations.SaveConnection, connection) }
                    second.call(ExecutionOperations.SaveAgent, AgentRegistration(AgentId("unused"), "Unused", "mock", cwd = dir.path))
                    second.call(ExecutionOperations.DeleteAgent, ExecutionRef("unused"))
                    assertFails { second.call(ExecutionOperations.DeleteAgent, ExecutionRef("external")) }
                    second.call(ChatOperations.Stop, StopParams(id))
                    awaitCondition("the run to stop", 5.seconds) { second.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).phase == ExecutionPhase.Idle }
                    second.call(ChatOperations.Send, SendParams(AgentId("external"), id, "permission"))
                    awaitCondition("a pending permission", 5.seconds) { second.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).pending.isNotEmpty() }
                    second.close()
                    val responder = KinuvoClient("http://127.0.0.1:$port", "chat-device", pairingCode = server.auth.pairing(false, false)!!.code)
                    client = responder
                    responder.connect()
                    assertFails { responder.call(ExecutionOperations.Catalog, Unit) }
                    assertFails { responder.call(ExecutionOperations.SaveConnection, connection) }
                    val approval = responder.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).pending.single()
                    assertEquals("Allow", (approval as PendingInteraction.HarnessApproval).options.single().label)
                    val answer = RespondParams(id, approval.id, InteractionAnswer.Harness(kotlinx.serialization.json.Json.parseToJsonElement("""{"optionId":"yes"}""")))
                    assertFails { responder.call(SessionOperations.Respond, answer) }
                    assertFails { responder.call(SessionOperations.Respond, answer.copy(answer = InteractionAnswer.Harness(kotlinx.serialization.json.JsonNull))) }
                    val manager = KinuvoClient("http://127.0.0.1:$port", "manager", token = token).also { it.connect() }
                    try {
                        assertTrue(manager.call(SessionOperations.Respond, answer))
                        assertFalse(manager.call(SessionOperations.Respond, answer))
                    } finally { manager.close() }
                    awaitCondition("the run to go idle", 5.seconds) { responder.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).phase == ExecutionPhase.Idle }
                    responder.call(ChatOperations.Send, SendParams(AgentId("external"), id, "question"))
                    awaitCondition("a pending question", 5.seconds) { responder.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).pending.isNotEmpty() }
                    val question = responder.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).pending.single()
                    assertEquals("example.test", (question as PendingInteraction.OpenLink).site)
                    assertTrue(responder.call(SessionOperations.Respond, RespondParams(id, question.id, InteractionAnswer.Harness(kotlinx.serialization.json.Json.parseToJsonElement("""{"opened":false}""")))))
                    awaitCondition("the run to go idle", 5.seconds) { responder.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).phase == ExecutionPhase.Idle }
                    responder.close()
                    server.stop()
                    server = JvmServerHost(JvmAgentRuntime(home = Path(dir.path)), externalHarness = ::toolFreeHarness)
                    val restartedPort = server.start("127.0.0.1", 0, schedule = false)
                    val third = KinuvoClient("http://127.0.0.1:$restartedPort", "manager", token = token)
                    client = third
                    third.connect()
                    assertEquals("external", third.call(ExecutionOperations.Catalog, Unit).agents.single { !it.archived }.id.value)
                    assertEquals(ExecutionPhase.Lost, third.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).phase)
                    assertEquals("external", third.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).externalSessionId)
                    val saved = third.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).messages
                    val resumed = third.call(ExecutionOperations.Resume, ExecutionRef(id.value))
                    assertEquals(id, resumed.sessionId)
                    assertEquals(saved, resumed.messages.take(saved.size))
                    assertTrue(resumed.messages.any { it.role == "notice" && it.text.contains("disconnected") })
                    assertEquals("external", resumed.externalSessionId)
                    third.call(ExecutionOperations.Close, ExecutionRef(id.value))
                    third.call(ExecutionOperations.DeleteAgent, ExecutionRef("external"))
                    third.call(ExecutionOperations.Close, ExecutionRef(id.value))
                    assertEquals(resumed.messages, third.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).messages)
                } finally { client?.close(); server.stop(); dir.deleteRecursively() }
            }
        }
    }
}
