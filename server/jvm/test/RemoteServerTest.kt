package kinuvo.server.jvm

import kinuvo.testing.server.withToolFreeFixture
import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kotlin.time.Duration.Companion.milliseconds
import kinuvo.testing.harness.awaitCondition
import kinuvo.testing.harness.scriptedModel
import kinuvo.providers.codex.CodexProvider
import kinuvo.providers.codex.CodexAuth
import kinuvo.server.plugin.PrivateFile
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.flowOf
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.io.files.Path
import kotlin.test.*
import kinuvo.server.providers.ModelProviders

private val systemSources = Sources.system()

private class RemoteServerTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    fun sourceHost(dir: java.io.File) = JvmServerHost(JvmAgentRuntime(home = Path(dir.resolve("source").path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(dir.path, "none.json"))))), modelFactory = { scriptedModel { _, _ -> flowOf(StreamFrame.TextDelta("remote native reply"), StreamFrame.End()) } }, sources = systemSources), externalHarness = ::toolFreeHarness, remoteHarness = { it.withToolFreeFixture() })

    suspend fun resumeFixture(revoke: Boolean) {
        val dir = temporaryDirectories.create("kinuvo-remote-resume-test").toFile()
        val source = sourceHost(dir)
        var local = JvmServerHost(JvmAgentRuntime(home = Path(dir.resolve("local").path)), externalHarness = ::toolFreeHarness, remoteHarness = { it.withToolFreeFixture() })
        val clients = mutableListOf<KinuvoClient>()
        try {
            val sourcePort = source.start("127.0.0.1", 0, schedule = false)
            var localPort = local.start("127.0.0.1", 0, schedule = false)
            val origin = KinuvoClient("http://127.0.0.1:$sourcePort", "manager", pairingCode = source.auth.pairing(false, true)!!.code).also { clients.add(it); it.connect() }
            var destination = KinuvoClient("http://127.0.0.1:$localPort", "manager", pairingCode = local.auth.pairing(false, true)!!.code).also { clients.add(it); it.connect() }
            val managerToken = requireNotNull(destination.token)
            val token = origin.call(ExecutionOperations.Grant, ExposureGrant("link", setOf(AgentId("default"))))
            destination.call(ExecutionOperations.SaveRemote, SaveRemoteLink("source", "http://127.0.0.1:$sourcePort", token))
            destination.call(ExecutionOperations.SaveConnection, HarnessConnection("remote", "Source", ExecutionConnection.Remote("source")))
            destination.call(ExecutionOperations.SaveAgent, AgentRegistration(AgentId("alias"), "Alias", "remote", remoteAgentId = "default"))
            val id = destination.call(SessionOperations.Create, AgentRef(AgentId("alias"))).id
            destination.call(ChatOperations.Send, SendParams(AgentId("alias"), id, "first"))
            awaitCondition("the first reply") { destination.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).let { it.phase == ExecutionPhase.Idle && it.messages.any { m -> m.text == "remote native reply" } } }
            val sourceSession = requireNotNull(destination.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).externalSessionId)
            suspend fun sourceSessions() = run { origin.call(SessionOperations.List, SessionsParams(AgentId("default"))).sessions.size }
            val before = sourceSessions()
            destination.close()
            local.stop()
            local = JvmServerHost(JvmAgentRuntime(home = Path(dir.resolve("local").path)), externalHarness = ::toolFreeHarness, remoteHarness = { it.withToolFreeFixture() })
            localPort = local.start("127.0.0.1", 0, schedule = false)
            destination = KinuvoClient("http://127.0.0.1:$localPort", "manager", token = managerToken).also { clients.add(it); it.connect() }
            val lost = destination.call(ExecutionOperations.Snapshot, ExecutionRef(id.value))
            assertEquals(ExecutionPhase.Lost, lost.phase)
            assertEquals(sourceSession, lost.externalSessionId)
            if (revoke) {
                origin.call(ExecutionOperations.Revoke, ExecutionRef("link"))
                assertFails { destination.call(ExecutionOperations.Resume, ExecutionRef(id.value)) }
                assertEquals(ExecutionPhase.Lost, destination.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).phase)
                return
            }
            destination.call(ExecutionOperations.Resume, ExecutionRef(id.value))
            assertEquals(before, sourceSessions())
            assertEquals(sourceSession, destination.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).externalSessionId)
            destination.call(ChatOperations.Send, SendParams(AgentId("alias"), id, "second"))
            awaitCondition("the second reply") { destination.call(SessionOperations.History, HistoryParams(AgentId("alias"), id, 100)).map { it.entry }.filterIsInstance<SessionEntry.AssistantMessage>().size == 2 }
            val history = destination.call(SessionOperations.History, HistoryParams(AgentId("alias"), id, 100)).map { it.entry }
            assertEquals(listOf("first", "second"), history.filterIsInstance<SessionEntry.UserMessage>().map { it.text })
            assertEquals(listOf("remote native reply", "remote native reply"), history.filterIsInstance<SessionEntry.AssistantMessage>().map { it.text })
            awaitCondition("the completed execution and drained replay") { destination.call(ExecutionOperations.Snapshot, ExecutionRef(id.value)).let { it.phase == ExecutionPhase.Idle && it.messages.count { m -> m.text == "remote native reply" } == 2 } }
            assertEquals(2, destination.call(SessionOperations.History, HistoryParams(AgentId("alias"), id, 100)).map { it.entry }.filterIsInstance<SessionEntry.AssistantMessage>().size)
        } finally { clients.forEach { it.close() }; local.stop(); source.stop(); dir.deleteRecursively() }
    }
}

val RemoteServerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { RemoteServerTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("scoped remote execution") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-remote-test").toFile()
                val script = dir.resolve("agent.py")
                val requests = dir.resolve("requests.jsonl")
                script.writeText("""
                    import sys,json
                    def emit(v): print(json.dumps(v),flush=True)
                    for line in sys.stdin:
                        with open(sys.argv[1], 'a') as trace: trace.write(line)
                        r=json.loads(line); m=r.get('method')
                        if m=='initialize': emit({'jsonrpc':'2.0','id':r['id'],'result':{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'mock','version':'1'},'capabilities':{}}})
                        elif m=='session/new': emit({'jsonrpc':'2.0','id':r['id'],'result':{'sessionId':'external'}})
                        elif m=='session/prompt':
                            emit({'jsonrpc':'2.0','id':r['id'],'result':{}})
                            text=r['params']['prompt'][0]['text']
                            if text=='permission': emit({'jsonrpc':'2.0','id':'p','method':'session/request_permission','params':{'sessionId':'external','title':'Run?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
                            if text=='question': emit({'jsonrpc':'2.0','id':'q','method':'elicitation/create','params':{'sessionId':'external','message':'Name?','mode':'form','requestedSchema':{'type':'object','properties':{}}}})
                        elif r.get('id') in ['p','q']: emit({'jsonrpc':'2.0','method':'session/update','params':{'sessionId':'external','update':{'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'}}})
                        elif m=='session/cancel': emit({'jsonrpc':'2.0','method':'session/update','params':{'sessionId':'external','update':{'sessionUpdate':'state_update','state':'idle','stopReason':'cancelled'}}})
                """.trimIndent())
                val source = JvmServerHost(JvmAgentRuntime(home = Path(dir.resolve("source").path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(dir.path, "none.json"))))), modelFactory = { scriptedModel { _, _ -> flowOf(StreamFrame.TextDelta("remote native reply"), StreamFrame.End()) } }, sources = systemSources), externalHarness = ::toolFreeHarness, remoteHarness = { it.withToolFreeFixture() })
                val local = JvmServerHost(JvmAgentRuntime(home = Path(dir.resolve("local").path)), externalHarness = ::toolFreeHarness, remoteHarness = { it.withToolFreeFixture() })
                val clients = mutableListOf<KinuvoClient>()
                suspend fun manager(server: JvmServerHost, port: Int): KinuvoClient = KinuvoClient("http://127.0.0.1:$port", "manager", pairingCode = server.auth.pairing(false, true)!!.code).also { clients.add(it); it.connect() }
                try {
                    val sourcePort = source.start("127.0.0.1", 0, schedule = false)
                    val localPort = local.start("127.0.0.1", 0, schedule = false)
                    val origin = manager(source, sourcePort)
                    var destination = manager(local, localPort)
                    origin.call(ExecutionOperations.SaveConnection, HarnessConnection("acp", "ACP", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", script.path, requests.path))))
                    for (id in listOf("exposed", "private")) origin.call(ExecutionOperations.SaveAgent, AgentRegistration(AgentId(id), id, "acp", cwd = dir.path))
                    val nativeToken = origin.call(ExecutionOperations.Grant, ExposureGrant("native", setOf(AgentId("default"))))
                    destination.call(ExecutionOperations.SaveRemote, SaveRemoteLink("native-source", "http://127.0.0.1:$sourcePort", nativeToken))
                    destination.call(ExecutionOperations.SaveConnection, HarnessConnection("native-remote", "Native source", ExecutionConnection.Remote("native-source")))
                    destination.call(ExecutionOperations.SaveAgent, AgentRegistration(AgentId("native-alias"), "Native local alias", "native-remote", remoteAgentId = "default"))
                    val nativeId = destination.call(SessionOperations.Create, AgentRef(AgentId("native-alias"))).id
                    destination.call(ChatOperations.Send, SendParams(AgentId("native-alias"), nativeId, "hello native"))
                    awaitCondition("the remote native reply") { destination.call(ExecutionOperations.Snapshot, ExecutionRef(nativeId.value)).messages.any { it.text == "remote native reply" } }
                    val token = origin.call(ExecutionOperations.Grant, ExposureGrant("link", setOf(AgentId("exposed"))))
                    destination.call(ExecutionOperations.SaveRemote, SaveRemoteLink("source", "http://127.0.0.1:$sourcePort", token))
                    destination.call(ExecutionOperations.SaveConnection, HarnessConnection("remote", "Source", ExecutionConnection.Remote("source")))
                    assertEquals(listOf("exposed"), destination.call(ExecutionOperations.DiscoverRemote, ExecutionRef("source")).agents.map { it.id.value })
                    val scoped = KinuvoClient("http://127.0.0.1:$sourcePort", "linked", token = token).also { clients.add(it); it.connect() }
                    assertFails { scoped.call(AgentOperations.List, Unit) }
                    assertFails { scoped.call(ExecutionOperations.CallRemote, RemoteExecutionCall(AgentId("private"), action = "create")) }
                    destination.call(ExecutionOperations.SaveAgent, AgentRegistration(AgentId("alias"), "Local alias", "remote", remoteAgentId = "exposed"))
                    val id = destination.call(SessionOperations.Create, AgentRef(AgentId("alias"))).id
                    val initial = destination.call(ExecutionOperations.Snapshot, ExecutionRef(id.value))
                    assertNotEquals(id.value, initial.externalSessionId)
                    suspend fun snapshot() = destination.call(ExecutionOperations.Snapshot, ExecutionRef(id.value))
                    suspend fun waitFor(predicate: (ExecutionSnapshot) -> Boolean) {
                        val completed = runCatching { awaitCondition("the expected remote state", interval = 25.milliseconds) { predicate(snapshot()) } }.isSuccess
                        if (!completed) {
                            val receiving = snapshot()
                            val sourceSnapshot = receiving.externalSessionId?.let { origin.call(ExecutionOperations.Snapshot, ExecutionRef(it)) }
                            fail("Remote execution did not reach the expected state. Receiving: $receiving; source: $sourceSnapshot; requests: ${requests.takeIf { it.exists() }?.readText()}")
                        }
                    }
                    destination.call(ChatOperations.Send, SendParams(AgentId("alias"), id, "wait"))
                    waitFor { it.phase == ExecutionPhase.Running && it.messages.any { m -> m.text == "wait" } }
                    destination.call(ChatOperations.Stop, StopParams(id))
                    waitFor { it.phase == ExecutionPhase.Idle }
                    destination.call(ChatOperations.Send, SendParams(AgentId("alias"), id, "permission"))
                    waitFor { it.pending.isNotEmpty() }
                    val reconnectToken = requireNotNull(destination.token)
                    destination.close()
                    destination = KinuvoClient("http://127.0.0.1:$localPort", "manager", token = reconnectToken).also { clients.add(it); it.connect() }
                    val approval = snapshot().pending.single()
                    val otherToken = origin.call(ExecutionOperations.Grant, ExposureGrant("other-link", setOf(AgentId("exposed"))))
                    val other = KinuvoClient("http://127.0.0.1:$sourcePort", "other-linked", token = otherToken).also { clients.add(it); it.connect() }
                    val otherSession = requireNotNull(other.call(ExecutionOperations.CallRemote, RemoteExecutionCall(AgentId("exposed"), action = "create")).snapshot).sessionId
                    val sourceSession = requireNotNull(snapshot().externalSessionId)
                    assertFails { other.call(ExecutionOperations.CallRemote, RemoteExecutionCall(AgentId("exposed"), SessionId(sourceSession), "snapshot")) }
                    assertFails { other.call(ExecutionOperations.CallRemote, RemoteExecutionCall(AgentId("exposed"), SessionId(sourceSession), "answer", requestId = approval.id, answer = InteractionAnswer.Harness(kotlinx.serialization.json.JsonNull))) }
                    assertFails { scoped.call(ExecutionOperations.CallRemote, RemoteExecutionCall(AgentId("exposed"), otherSession, "snapshot")) }
                    assertFails { scoped.call(ExecutionOperations.CallRemote, RemoteExecutionCall(AgentId("exposed"), otherSession, "cancel")) }
                    assertEquals("Allow", (approval as PendingInteraction.HarnessApproval).options.single().label)
                    val answer = RespondParams(id, approval.id, InteractionAnswer.Harness(kotlinx.serialization.json.Json.parseToJsonElement("""{"optionId":"yes"}""")))
                    assertFails { destination.call(SessionOperations.Respond, answer.copy(answer = InteractionAnswer.Harness(kotlinx.serialization.json.Json.parseToJsonElement("""{"optionId":"not-offered"}""")))) }
                    assertTrue(destination.call(SessionOperations.Respond, answer))
                    assertFalse(destination.call(SessionOperations.Respond, answer))
                    waitFor { it.phase == ExecutionPhase.Idle }
                    destination.call(ChatOperations.Send, SendParams(AgentId("alias"), id, "question"))
                    waitFor { it.pending.isNotEmpty() }
                    val question = snapshot().pending.single()
                    assertTrue(destination.call(SessionOperations.Respond, RespondParams(id, question.id, InteractionAnswer.Harness(kotlinx.serialization.json.JsonNull))))
                    waitFor { it.phase == ExecutionPhase.Idle }
                    assertTrue(destination.call(SessionOperations.History, HistoryParams(AgentId("alias"), id, 100)).isNotEmpty())
                    val nativeHistory = destination.call(SessionOperations.History, HistoryParams(AgentId("native-alias"), nativeId, 100)).map { it.entry }
                    assertEquals(listOf("remote native reply"), nativeHistory.filterIsInstance<SessionEntry.AssistantMessage>().map { it.text })
                    assertEquals(listOf("hello native"), nativeHistory.filterIsInstance<SessionEntry.UserMessage>().map { it.text })
                    origin.call(ExecutionOperations.Revoke, ExecutionRef("link"))
                    waitFor { it.phase == ExecutionPhase.Lost }
                } finally { clients.forEach { it.close() }; local.stop(); source.stop(); dir.deleteRecursively() }
            }
        }

        test("linked session resumes after restart") {
            with(it) {
                resumeFixture(revoke = false)
            }
        }

        test("revoked link fails resume cleanly") {
            with(it) {
                resumeFixture(revoke = true)
            }
        }
    }
}
