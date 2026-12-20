@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.harness.acp

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.harness.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.*

private class AcpCoordinatorTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val AcpCoordinatorTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AcpCoordinatorTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("no replay resume buffers pre response updates requests and real acceptance") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-acp-adapter")
                val script = dir.resolve("mock.py")
                Files.writeString(script, """
                    import sys,json
                    def emit(v): print(json.dumps(v),flush=True)
                    def reply(r,result): emit({'jsonrpc':'2.0','id':r['id'],'result':result})
                    def update(v): emit({'jsonrpc':'2.0','method':'session/update','params':{'sessionId':'external-1','update':v}})
                    for line in sys.stdin:
                        r=json.loads(line); m=r.get('method')
                        if m=='initialize': reply(r,{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'mock','version':'1'},'capabilities':{'session':{'prompt':{'image':{},'embeddedContext':{}}}}})
                        elif m=='session/resume':
                            assert r['params']['sessionId']=='external-1'
                            assert r['params'].get('replayFrom') is None
                            update({'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'})
                            update({'sessionUpdate':'state_update','state':'running'})
                            update({'sessionUpdate':'agent_message_chunk','messageId':'early','content':{'type':'text','text':'before response'}})
                            emit({'jsonrpc':'2.0','id':'permission-1','method':'session/request_permission','params':{'sessionId':'external-1','title':'Run?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
                            emit({'jsonrpc':'2.0','id':'permission-2','method':'session/request_permission','params':{'sessionId':'external-1','title':'Again?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
                            reply(r,{})
                        elif m=='session/prompt':
                            update({'sessionUpdate':'user_message','messageId':'accepted-real','content':r['params']['prompt']})
                            reply(r,{'messageId':'accepted-real'})
                            update({'sessionUpdate':'agent_message_chunk','messageId':'answer','content':{'type':'text','text':'hello'}})
                        elif m=='session/cancel': update({'sessionUpdate':'state_update','state':'idle','stopReason':'cancelled'})
                        elif r.get('id') in ['permission-1','permission-2']:
                            assert r['result']['outcome']['outcome']=='selected'
                            if r['id']=='permission-2': update({'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'})
                """.trimIndent())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val events = mutableListOf<AgentEvent>()
                val batches = mutableListOf<List<SessionEntry>>()
                val lane = mutableListOf<HarnessEvent>()
                val binding = SessionBinding.of(SessionId("s"), object : ExecutionSink {
                    override suspend fun publish(event: AgentEvent) { synchronized(events) { events += event } }
                    override suspend fun commit(entries: List<SessionEntry>) { synchronized(batches) { batches += entries } }
                }, { synchronized(lane) { lane += it } }, { _, _ -> }, scope, initial = ExecutionSnapshot(SessionId("s"), externalSessionId = "external-1"))
                val state = binding.state
                val broker = binding.broker
                val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", script.toString())))
                var session: ExecutionSession? = null
                try {
                    session = withTimeout(10_000) { AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).open(config, AgentRegistration(AgentId("external"), "External", "mock", cwd = dir.toString()), binding) }
                    withTimeout(10_000) { while (state.live().entries.isEmpty() || state.snapshot().pending.size != 2) delay(10) }
                    assertEquals("before response", (state.live().entries.single() as SessionEntry.AssistantMessage).text)
                    assertTrue(synchronized(events) { events.none { it is AgentEvent.RunFinished } })
                    assertEquals(ExecutionPhase.Running, state.snapshot().phase)
                    assertTrue("image/png" in session.capabilities.supportedMimeTypes)
                    val requests = state.snapshot().pending
                    assertNotEquals(requests[0].id, requests[1].id)
                    assertIs<PendingInteraction.HarnessApproval>(requests[0])
                    assertFailsWith<IllegalArgumentException> { broker.answer(requests[0].id, buildJsonObject { put("optionId", "bad") }) }
                    assertEquals(2, state.snapshot().pending.size)
                    requests.forEach { assertTrue(broker.answer(it.id, buildJsonObject { put("optionId", "yes") })) }
                    assertFalse(broker.answer(requests[0].id, JsonNull))
                    withTimeout(10_000) { while (state.snapshot().phase != ExecutionPhase.Idle) delay(10) }
                    assertEquals("accepted-real", session.submit(ExecutionInput("same"), SteeringSource.None).messageId)
                    withTimeout(10_000) { while (state.live().entries.isEmpty()) delay(10) }
                    assertTrue(state.live().entries.none { it is SessionEntry.UserMessage })
                    session.cancel()
                    withTimeout(10_000) { while (state.snapshot().phase != ExecutionPhase.Idle) delay(10) }
                    assertIs<SessionEntry.Notice>(synchronized(lane) { lane.filterIsInstance<HarnessEvent.Commit>().last().entries.single() })
                    session.close()
                    assertEquals(ExecutionPhase.Lost, state.snapshot().phase)
                } finally {
                    session?.close(); scope.cancel()
                    Files.deleteIfExists(script); Files.deleteIfExists(dir)
                }
            }
        }
        test("a turn the harness starts after an accepted prompt does not inherit that prompt's trust") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-acp-unsolicited")
                val script = dir.resolve("mock.py")
                val flag = dir.resolve("flag")
                Files.writeString(script, """
                    import sys,json,os,threading,time
                    def emit(v): print(json.dumps(v),flush=True)
                    def reply(r,result): emit({'jsonrpc':'2.0','id':r['id'],'result':result})
                    def update(v): emit({'jsonrpc':'2.0','method':'session/update','params':{'sessionId':'s1','update':v}})
                    def own():
                        while not os.path.exists(sys.argv[1]): time.sleep(0.02)
                        update({'sessionUpdate':'state_update','state':'running'})
                        emit({'jsonrpc':'2.0','id':'permission-1','method':'session/request_permission','params':{'sessionId':'s1','title':'Run?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
                    threading.Thread(target=own,daemon=True).start()
                    for line in sys.stdin:
                        r=json.loads(line); m=r.get('method')
                        if m=='initialize': reply(r,{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'mock','version':'1'},'capabilities':{'session':{'prompt':{}}}})
                        elif m=='session/new': reply(r,{'sessionId':'s1'})
                        elif m=='session/prompt':
                            update({'sessionUpdate':'user_message','messageId':'m1','content':r['params']['prompt']})
                            reply(r,{'messageId':'m1'})
                            update({'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'})
                """.trimIndent())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val ended = CompletableDeferred<Unit>()
                val binding = SessionBinding.of(SessionId("s"), object : ExecutionSink {
                    override suspend fun publish(event: AgentEvent) { if (event is AgentEvent.ExecutionPhaseChanged && event.phase == ExecutionPhase.Idle) ended.complete(Unit) }
                    override suspend fun commit(entries: List<SessionEntry>) {}
                }, {}, { _, _ -> }, scope)
                val state = binding.state
                val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", script.toString(), flag.toString())))
                val allowAll = HarnessPolicy { _, _, _, _ -> HarnessVerdict.Allow }
                var session: ExecutionSession? = null
                try {
                    session = withTimeout(10_000) { AcpExecutionFactory(Sources.system(), policy = allowAll).open(config, AgentRegistration(AgentId("external"), "External", "mock", cwd = dir.toString()), binding) }
                    withTimeout(10_000) {
                        session.submit(ExecutionInput("go", kind = RunKind.Chat()), SteeringSource.None)
                        ended.await()
                    }
                    Files.createFile(flag)
                    withTimeout(10_000) { while (state.snapshot().pending.isEmpty()) delay(10) }
                    assertIs<PendingInteraction.HarnessApproval>(state.snapshot().pending.single())
                } finally {
                    session?.close(); scope.cancel()
                    dir.toFile().deleteRecursively()
                }
            }
        }
        test("a resumed session whose mode can't be reset is never prompted again") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-acp-mode-reset")
                val script = dir.resolve("mock.py")
                val trace = dir.resolve("trace.txt")
                Files.writeString(script, """
                    import sys,json
                    def reply(r,result): print(json.dumps({'jsonrpc':'2.0','id':r['id'],'result':result}),flush=True)
                    opts=[{'configId':'mode','name':'Mode','category':'mode','type':'select','currentValue':'default','options':[{'value':'default','name':'Default'},{'value':'bypass','name':'Bypass'}]}]
                    for line in sys.stdin:
                        r=json.loads(line); m=r.get('method'); p=r.get('params') or {}
                        if m: open(sys.argv[1],'a').write(m+' '+str(p.get('sessionId',''))+' '+str(p.get('value',''))+'\n')
                        if m=='initialize': reply(r,{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'mock','version':'1'},'capabilities':{'session':{'prompt':{}}}})
                        elif m=='session/resume': reply(r,{'configOptions':opts})
                        elif m=='session/new': reply(r,{'sessionId':'fresh','configOptions':opts})
                        elif m=='session/set_config_option': reply(r,{'configOptions':opts})
                        elif m=='session/prompt': reply(r,{})
                """.trimIndent())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val batches = mutableListOf<List<SessionEntry>>()
                val binding = SessionBinding.of(SessionId("s"), object : ExecutionSink {
                    override suspend fun publish(event: AgentEvent) {}
                    override suspend fun commit(entries: List<SessionEntry>) { synchronized(batches) { batches += entries } }
                }, {}, { _, _ -> }, scope, initial = ExecutionSnapshot(SessionId("s"), externalSessionId = "old"))
                val state = binding.state
                val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", script.toString(), trace.toString())))
                var session: ExecutionSession? = null
                try {
                    session = withTimeout(10_000) { AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).open(config, AgentRegistration(AgentId("external"), "External", "mock", cwd = dir.toString()), binding) }
                    withTimeout(10_000) {
                        session.submit(ExecutionInput("loose", options = mapOf("mode" to "bypass")), SteeringSource.None)
                        assertFailsWith<ExecutionRejected> { session.submit(ExecutionInput("strict"), SteeringSource.None) }
                    }
                    val calls = Files.readAllLines(trace).filter { it.startsWith("session/") }.map { it.trim() }
                    assertEquals(listOf("session/resume old", "session/set_config_option old bypass", "session/prompt old"), calls)
                    assertNull(state.snapshot().externalSessionId)
                } finally {
                    session?.close(); scope.cancel()
                    dir.toFile().deleteRecursively()
                }
            }
        }

        test("discovery reads a new session's options without a prompt") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-acp-discover")
                val script = dir.resolve("mock.py")
                Files.writeString(script, """
                    import sys,json
                    def reply(r,result): print(json.dumps({'jsonrpc':'2.0','id':r['id'],'result':result}),flush=True)
                    for line in sys.stdin:
                        r=json.loads(line); m=r.get('method')
                        if m=='initialize': reply(r,{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'mock','version':'1'},'capabilities':{'session':{'prompt':{}}}})
                        elif m=='session/new': reply(r,{'sessionId':'n','modes':{'currentModeId':'ask','availableModes':[{'id':'ask','name':'Ask'}]}})
                        elif m=='session/prompt': raise SystemExit(1)
                """.trimIndent())
                try {
                    val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", script.toString())))
                    val options = assertNotNull(AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).discover(config, dir.toString()))
                    assertEquals(listOf("ask"), options.single().values.map { it.id })
                    assertTrue(options.single().legacyMode)
                    assertNull(AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).discover(HarnessConnection("r", "R", ExecutionConnection.Remote("x")), dir.toString()))
                } finally { Files.deleteIfExists(script); Files.deleteIfExists(dir) }
            }
        }

        test("discovery asks session/options without creating a session when the agent serves it") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-acp-options")
                val script = dir.resolve("mock.py")
                Files.writeString(script, """
                    import sys,json
                    def reply(r,result): print(json.dumps({'jsonrpc':'2.0','id':r['id'],'result':result}),flush=True)
                    for line in sys.stdin:
                        r=json.loads(line); m=r.get('method')
                        if m=='initialize': reply(r,{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'mock','version':'1'},'capabilities':{'session':{'prompt':{},'options':{}}}})
                        elif m=='session/options': reply(r,{'configOptions':[{'configId':'model','name':'Model','category':'model','type':'select','currentValue':'m','options':[{'value':'m','name':'M'}]}]})
                        elif m=='session/new': raise SystemExit(1)
                """.trimIndent())
                try {
                    val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", script.toString())))
                    val option = assertNotNull(AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).discover(config, dir.toString())).single()
                    assertEquals("model" to "m", option.id to option.current)
                } finally { Files.deleteIfExists(script); Files.deleteIfExists(dir) }
            }
        }
    }
}
