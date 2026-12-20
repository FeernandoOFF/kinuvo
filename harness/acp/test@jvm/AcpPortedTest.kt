@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.harness.acp

import kinuvo.sources.system
import kinuvo.sources.Sources
import kinuvo.sources.IdSource
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.*

private const val HEAD = """
import sys,json
def emit(v): print(json.dumps(v),flush=True)
def reply(r,result): emit({'jsonrpc':'2.0','id':r['id'],'result':result})
def update(v): emit({'jsonrpc':'2.0','method':'session/update','params':{'sessionId':'external-1','update':v}})
"""

private class Ported(script: String, val dir: java.nio.file.Path, lane: HarnessSink? = null, publish: suspend (AgentEvent) -> Unit = {}) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val seen = mutableListOf<HarnessEvent>()
    val committed = mutableListOf<SessionEntry>()
    val sink = object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) { publish(event) }
        override suspend fun commit(entries: List<SessionEntry>) { synchronized(committed) { committed += entries } }
    }
    val binding = SessionBinding.of(SessionId("s"), sink, lane ?: HarnessSink { synchronized(seen) { seen += it } }, { _, _ -> }, scope)
    val file = dir.resolve("mock.py").also { Files.writeString(it, HEAD + script) }
    suspend fun open(factory: AcpExecutionFactory = AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask)): ExecutionSession {
        val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", file.toString())))
        return factory.open(config, AgentRegistration(AgentId("external"), "External", "mock", cwd = dir.toString()), binding)
    }
    fun snapshot() = synchronized(seen) { seen.toList() }
    fun notices() = (snapshot().filterIsInstance<HarnessEvent.Commit>().flatMap { it.entries } + synchronized(committed) { committed.toList() }).filterIsInstance<SessionEntry.Notice>().filter { it.code == "harness_call_denied" }
    suspend fun until(condition: (List<HarnessEvent>) -> Boolean) = withTimeout(10_000) { while (!condition(snapshot())) delay(10) }
}

private fun server(branches: String) = """
for line in sys.stdin:
    r=json.loads(line); m=r.get('method')
    if m=='initialize': reply(r,{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'mock','version':'1'},'capabilities':{'session':{'prompt':{}}}})
    elif m=='session/new': reply(r,{'sessionId':'external-1'})
""" + branches.trimEnd().lines().joinToString("\n") { "    $it" } + "\n"

val AcpPortedTest by testSuite(testConfig = TestConfig.testScope(false)) {

    test("an accepted chat prompt keeps trusted calls allowed while its turn runs") {
        val dir = Files.createTempDirectory("kinuvo-acp-ported")
        val rig = Ported(server("""
elif m=='session/prompt':
    update({'sessionUpdate':'state_update','state':'running'})
    reply(r,{'messageId':'u'})
    emit({'jsonrpc':'2.0','id':'p1','method':'session/request_permission','params':{'sessionId':'external-1','title':'One?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
elif r.get('id')=='p1':
    open('chosen','w').write(r['result']['outcome'].get('optionId','none'))
    update({'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'})
""".trimStart()), dir)
        val session = rig.open(AcpExecutionFactory(Sources.system(), policy = { _, _, kind, _ ->
            if ((kind as? RunKind.Chat)?.voice == false) HarnessVerdict.Allow else HarnessVerdict.Ask
        }))
        try {
            rig.scope.launch { runCatching { session.submit(ExecutionInput("go", runId = RunId("c"), kind = RunKind.Chat()), SteeringSource.None) } }
            withTimeout(10_000) { while (!Files.exists(dir.resolve("chosen"))) delay(20) }
            assertEquals("yes", Files.readString(dir.resolve("chosen")))
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a second refusal cannot bring back an earlier pending voice prompt") {
        val dir = Files.createTempDirectory("kinuvo-acp-ported")
        val rig = Ported(server("""
elif m=='session/prompt':
    if 'old' not in globals():
        old=r
        update({'sessionUpdate':'state_update','state':'running'})
        update({'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'})
    else:
        emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':-32000,'message':'busy'}})
        emit({'jsonrpc':'2.0','id':'p1','method':'session/request_permission','params':{'sessionId':'external-1','title':'One?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
elif r.get('id')=='p1':
    open('chosen','w').write(r['result']['outcome'].get('optionId','none'))
""".trimStart()), dir)
        val observedKind = CompletableDeferred<RunKind>()
        val session = rig.open(AcpExecutionFactory(Sources.system(), policy = { _, _, kind, _ ->
            observedKind.complete(kind)
            if ((kind as? RunKind.Chat)?.voice == true) HarnessVerdict.Allow else HarnessVerdict.Ask
        }))
        try {
            val voice = rig.scope.async { session.submit(ExecutionInput("voice", runId = RunId("voice"), kind = RunKind.Chat(voice = true)), SteeringSource.None) }
            rig.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            voice.cancelAndJoin()
            val chat = rig.scope.async { runCatching { session.submit(ExecutionInput("chat", runId = RunId("chat"), kind = RunKind.Chat()), SteeringSource.None) } }
            assertEquals(false, (withTimeout(10_000) { observedKind.await() } as RunKind.Chat).voice)
            withTimeout(10_000) { while (rig.binding.state.snapshot().pending.size != 1) yield() }
            assertFalse(Files.exists(dir.resolve("chosen")))
            assertFailsWith<ExecutionRejected> { chat.await().getOrThrow() }
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a permission immediately after refusal cannot use the refused voice kind") {
        val dir = Files.createTempDirectory("kinuvo-acp-ported")
        ProcessBuilder("mkfifo", dir.resolve("refuse").toString()).start().waitFor().also { assertEquals(0, it) }
        val freshStarted = CompletableDeferred<Unit>()
        val releaseFresh = CompletableDeferred<Unit>()
        var starts = 0
        val rig = Ported(server("""
elif m=='session/prompt':
    update({'sessionUpdate':'state_update','state':'running'})
    update({'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'})
    update({'sessionUpdate':'state_update','state':'running'})
    with open('refuse') as signal: signal.read()
    emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':-32000,'message':'busy'}})
    emit({'jsonrpc':'2.0','id':'p1','method':'session/request_permission','params':{'sessionId':'external-1','title':'One?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
elif r.get('id')=='p1':
    open('chosen','w').write(r['result']['outcome'].get('optionId','none'))
""".trimStart()), dir, publish = { event ->
            if (event is AgentEvent.ExecutionPhaseChanged && event.phase == ExecutionPhase.Running && ++starts == 2) {
                freshStarted.complete(Unit)
                releaseFresh.await()
            }
        })
        val observedKind = CompletableDeferred<RunKind>()
        val permissionEntered = CompletableDeferred<Unit>()
        val system = Sources.system()
        val sources = system.copy(ids = IdSource { permissionEntered.complete(Unit); system.ids.next() })
        val session = rig.open(AcpExecutionFactory(sources, policy = { _, _, kind, _ ->
            observedKind.complete(kind)
            if ((kind as? RunKind.Chat)?.voice == true) HarnessVerdict.Allow else HarnessVerdict.Ask
        }))
        try {
            val submitted = rig.scope.async { runCatching { session.submit(ExecutionInput("auto", runId = RunId("b"), kind = RunKind.Chat(voice = true)), SteeringSource.None) } }
            withTimeout(10_000) { freshStarted.await() }
            Files.writeString(dir.resolve("refuse"), "")
            withTimeout(10_000) { permissionEntered.await() }
            releaseFresh.complete(Unit)
            assertEquals(false, (withTimeout(10_000) { observedKind.await() } as RunKind.Chat).voice)
            withTimeout(10_000) { while (rig.binding.state.snapshot().pending.size != 1) yield() }
            assertFalse(Files.exists(dir.resolve("chosen")))
            assertFailsWith<ExecutionRejected> { withTimeout(10_000) { submitted.await().getOrThrow() } }
        } finally { releaseFresh.complete(Unit); session.close(); rig.scope.cancel() }
    }

    test("a refused Policy mode prevents the prompt") {
        val rig = Ported(server("""
elif m=='session/set_config_option': emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':-32602,'message':'mode refused'}})
elif m=='session/prompt':
    open('prompted','w').write('unsafe')
    reply(r,{})
""".trimStart()), Files.createTempDirectory("kinuvo-acp-policy-mode"))
        val session = rig.open()
        try {
            assertFailsWith<ExecutionRejected> { session.prompt(ExecutionInput("go", options = mapOf("mode" to "gated"))) }
            assertFalse(Files.exists(rig.dir.resolve("prompted")))
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a submitted turn reports start, output and one terminal under the requested id") {
        val rig = Ported(server("""
elif m=='session/prompt':
    update({'sessionUpdate':'user_message','messageId':'u','content':r['params']['prompt']})
    update({'sessionUpdate':'agent_message_chunk','messageId':'a','content':{'type':'text','text':'hello'}})
    reply(r,{'messageId':'u'})
    update({'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'})
""".trimStart()), Files.createTempDirectory("kinuvo-acp-ported"))
        val session = rig.open()
        try {
            withTimeout(10_000) { session.submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None) }
            rig.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            val events = rig.snapshot()
            assertEquals(RunId("r1"), (events.first() as HarnessEvent.TurnStarted).runId)
            assertEquals(listOf(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Completed)), events.filterIsInstance<HarnessEvent.TurnTerminal>())
            assertTrue(events.any { it is HarnessEvent.Commit })
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a cancelled turn ends once as cancelled") {
        val rig = Ported(server("""
elif m=='session/prompt':
    update({'sessionUpdate':'agent_message_chunk','messageId':'a','content':{'type':'text','text':'working'}})
    reply(r,{'messageId':'u'})
elif m=='session/cancel': update({'sessionUpdate':'state_update','state':'idle','stopReason':'cancelled'})
""".trimStart()), Files.createTempDirectory("kinuvo-acp-ported"))
        val session = rig.open()
        try {
            withTimeout(10_000) { session.submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None) }
            session.cancel()
            rig.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            delay(200)
            assertEquals(listOf(RunEndOutcome.Cancelled), rig.snapshot().filterIsInstance<HarnessEvent.TurnTerminal>().map { it.outcome })
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a turn stopped before its prompt reaches the harness ends once as cancelled and never sends the prompt") {
        val dir = Files.createTempDirectory("kinuvo-acp-ported")
        val rig = Ported(server("""
elif m=='session/set_config_option':
    open('option-seen','w').write('1')
    while not __import__('os').path.exists('go'): __import__('time').sleep(0.01)
    reply(r,{'configOptions':[]})
elif m=='session/prompt':
    open('prompt-seen','w').write('1')
    reply(r,{'messageId':'u'})
elif m=='session/cancel': update({'sessionUpdate':'state_update','state':'idle','stopReason':'cancelled'})
""".trimStart()), dir)
        val session = rig.open()
        try {
            val turn = rig.scope.launch { session.submit(ExecutionInput("hi", runId = RunId("r1"), options = mapOf("mode" to "gated")), SteeringSource.None) }
            withTimeout(10_000) { while (!Files.exists(dir.resolve("option-seen"))) delay(10) }
            turn.cancel(); withTimeout(5_000) { turn.join() }
            session.cancel()
            withTimeout(2_000) { while (rig.snapshot().none { it is HarnessEvent.TurnTerminal }) delay(10) }
            Files.writeString(dir.resolve("go"), "1")
            delay(300)
            assertEquals(listOf(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Cancelled)), rig.snapshot().filterIsInstance<HarnessEvent.TurnTerminal>())
            assertFalse(Files.exists(dir.resolve("prompt-seen")))
        } finally {
            Files.writeString(dir.resolve("go"), "1")
            withContext(NonCancellable) { withTimeoutOrNull(5_000) { session.close() }; rig.scope.cancel() }
        }
    }

    test("a process that dies reports the loss and no terminal") {
        val rig = Ported(server("""
elif m=='session/prompt':
    update({'sessionUpdate':'agent_message_chunk','messageId':'a','content':{'type':'text','text':'working'}})
    sys.exit(1)
""".trimStart()), Files.createTempDirectory("kinuvo-acp-ported"))
        val session = rig.open()
        try {
            runCatching { withTimeout(10_000) { session.submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None) } }
            rig.until { events -> events.any { it is HarnessEvent.Lost } }
            val events = rig.snapshot()
            assertEquals(1, events.count { it is HarnessEvent.Lost })
            assertTrue(events.none { it is HarnessEvent.TurnTerminal })
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a lane that closes the session from emit doesn't deadlock it") {
        val dir = Files.createTempDirectory("kinuvo-acp-ported")
        val rig = Ported(server("""
elif m=='session/prompt':
    update({'sessionUpdate':'agent_message_chunk','messageId':'a','content':{'type':'text','text':'working'}})
    reply(r,{'messageId':'u'})
""".trimStart()), dir)
        lateinit var session: ExecutionSession
        val closed = CompletableDeferred<Unit>()
        val reentrant = SessionBinding.of(SessionId("s"), rig.sink, { if (it is HarnessEvent.Output) { rig.scope.launch { session.cancel(); session.close(); closed.complete(Unit) } ; delay(Long.MAX_VALUE) } }, { _, _ -> }, rig.scope)
        val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", rig.file.toString())))
        session = AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).open(config, AgentRegistration(AgentId("external"), "External", "mock", cwd = dir.toString()), reentrant)
        try {
            runCatching { withTimeout(10_000) { session.submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None) } }
            withTimeout(10_000) { closed.await() }
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a prompt the harness refuses is rejected and leaves the lane silent") {
        val rig = Ported(server("""
elif m=='session/prompt':
    emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':-32000,'message':'busy'}})
""".trimStart()), Files.createTempDirectory("kinuvo-acp-ported"))
        val session = rig.open()
        try {
            assertFailsWith<ExecutionRejected> { withTimeout(10_000) { session.submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None) } }
            delay(200)
            assertEquals(emptyList(), rig.snapshot())
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a second submit waits for the first and its refusal leaks nothing") {
        val rig = Ported(server("""
elif m=='session/prompt':
    n=globals().get('n',0)+1; globals()['n']=n
    if n==1:
        update({'sessionUpdate':'agent_message_chunk','messageId':'a','content':{'type':'text','text':'one'}})
        def late(r=r):
            import time; time.sleep(0.4)
            reply(r,{'messageId':'u'})
            update({'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'})
        __import__('threading').Thread(target=late).start()
    else: emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':-32000,'message':'busy'}})
""".trimStart()), Files.createTempDirectory("kinuvo-acp-ported"))
        val session = rig.open()
        try {
            val first = rig.scope.async { session.submit(ExecutionInput("a", runId = RunId("a")), SteeringSource.None) }
            delay(100)
            val second = rig.scope.async { runCatching { session.submit(ExecutionInput("b", runId = RunId("b")), SteeringSource.None) } }
            delay(150)
            assertFalse(first.isCompleted)
            assertFalse(second.isCompleted)
            first.await()
            assertTrue(second.await().isFailure)
            rig.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            delay(200)
            val events = rig.snapshot()
            assertEquals(listOf(HarnessEvent.TurnTerminal(RunId("a"), RunEndOutcome.Completed)), events.filterIsInstance<HarnessEvent.TurnTerminal>())
            assertTrue(events.none { it is HarnessEvent.TurnStarted && it.runId == RunId("b") })
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a failed open returns and closes the process though the lane never takes the loss") {
        val dir = Files.createTempDirectory("kinuvo-acp-ported")
        val pid = dir.resolve("pid")
        val reached = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val rig = Ported("open('" + pid + "','w').write(str(__import__('os').getpid()))\n" + """
for line in sys.stdin:
    r=json.loads(line); m=r.get('method')
    if m=='initialize': reply(r,{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'mock','version':'1'},'capabilities':{'session':{'prompt':{}}}})
    elif m=='session/new': emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':-32000,'message':'no'}})
""", dir, HarnessSink { reached.complete(Unit); try { awaitCancellation() } finally { released.complete(Unit) } })
        try {
            assertFalse(assertFails { withTimeout(10_000) { rig.open() } } is TimeoutCancellationException)
            withTimeout(10_000) { reached.await() }
            rig.scope.cancel()
            withTimeout(10_000) { rig.scope.coroutineContext[Job]!!.join(); released.await() }
            val handle = ProcessHandle.of(Files.readString(pid).trim().toLong())
            withTimeout(10_000) { while (handle.isPresent && handle.get().isAlive) delay(20) }
        } finally { rig.scope.cancel() }
    }

    test("a submit while the harness runs its own turn is rejected and that turn still ends on the lane") {
        val rig = Ported(server("""
elif m=='session/cancel': update({'sessionUpdate':'state_update','state':'idle','stopReason':'cancelled'})
""".trimStart()).replace("reply(r,{'sessionId':'external-1'})", "reply(r,{'sessionId':'external-1'}); update({'sessionUpdate':'state_update','state':'running'}); update({'sessionUpdate':'agent_message_chunk','messageId':'h','content':{'type':'text','text':'busy'}})"), Files.createTempDirectory("kinuvo-acp-ported"))
        val session = rig.open()
        try {
            rig.until { events -> events.any { it is HarnessEvent.Output } }
            assertFailsWith<ExecutionRejected> { session.submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None) }
            session.cancel()
            rig.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            val events = rig.snapshot()
            assertEquals(listOf(null), events.filterIsInstance<HarnessEvent.TurnStarted>().map { it.runId })
            assertEquals(listOf(RunEndOutcome.Cancelled), events.filterIsInstance<HarnessEvent.TurnTerminal>().map { it.outcome })
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a runner that submits from the coroutine draining the lane doesn't deadlock") {
        val dir = Files.createTempDirectory("kinuvo-acp-ported")
        val rig = Ported(server("""
elif m=='session/prompt':
    update({'sessionUpdate':'agent_message_chunk','messageId':'a','content':{'type':'text','text':'one'}})
    def late(r=r):
        import time; time.sleep(0.3)
        reply(r,{'messageId':'u'})
        update({'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'})
    __import__('threading').Thread(target=late).start()
""".trimStart()), dir)
        lateinit var session: ExecutionSession
        val reentered = CompletableDeferred<Unit>()
        val terminal = CompletableDeferred<Unit>()
        val lane = HarnessSink { event ->
            if (event is HarnessEvent.TurnStarted && reentered.complete(Unit)) {
                runCatching { session.submit(ExecutionInput("b", runId = RunId("b")), SteeringSource.None) }
            }
            if (event is HarnessEvent.TurnTerminal) terminal.complete(Unit)
        }
        val binding = SessionBinding.of(SessionId("s"), rig.sink, lane, { _, _ -> }, rig.scope)
        val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", rig.file.toString())))
        session = AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).open(config, AgentRegistration(AgentId("external"), "External", "mock", cwd = dir.toString()), binding)
        try {
            withTimeout(10_000) { session.submit(ExecutionInput("a", runId = RunId("a")), SteeringSource.None) }
            withTimeout(10_000) { terminal.await() }
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a prompt accepted with only phase output still reaches the lane") {
        val rig = Ported(server("""
elif m=='session/prompt': reply(r,{'messageId':'u'})
""".trimStart()), Files.createTempDirectory("kinuvo-acp-ported"))
        val session = rig.open()
        try {
            withTimeout(10_000) { session.prompt(ExecutionInput("hi", runId = RunId("r1"))) }
            rig.until { events -> events.any { it is HarnessEvent.TurnStarted } }
            assertEquals(RunId("r1"), (rig.snapshot().first() as HarnessEvent.TurnStarted).runId)
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a missing executable leaves nothing running") {
        val rig = Ported(server(""), Files.createTempDirectory("kinuvo-acp-ported"))
        val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/nonexistent/kinuvo-acp-agent")))
        try {
            assertFails { withTimeout(10_000) { AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).open(config, AgentRegistration(AgentId("external"), "External", "mock", cwd = rig.dir.toString()), rig.binding) } }
            withTimeout(10_000) { while (rig.scope.coroutineContext[Job]!!.children.any { it.isActive }) delay(20) }
        } finally { rig.scope.cancel() }
    }

    test("a run kind only applies once its turn is dispatched, not when it is refused") {
        val rig = Ported(server("""
elif m=='session/prompt':
    emit({'jsonrpc':'2.0','id':'p1','method':'session/request_permission','params':{'sessionId':'external-1','title':'One?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
    def later():
        import time; time.sleep(1.0)
        emit({'jsonrpc':'2.0','id':'p2','method':'session/request_permission','params':{'sessionId':'external-1','title':'Two?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
    __import__('threading').Thread(target=later).start()
""".trimStart()), Files.createTempDirectory("kinuvo-acp-ported"))
        val session = rig.open(AcpExecutionFactory(Sources.system(), policy = { _, _, kind, _ -> if ((kind as? RunKind.Chat)?.voice == true) HarnessVerdict.Allow else HarnessVerdict.Ask }))
        try {
            val chat = rig.scope.async { runCatching { session.submit(ExecutionInput("chat", runId = RunId("a"), kind = RunKind.Chat()), SteeringSource.None) } }
            withTimeout(10_000) { while (rig.binding.state.snapshot().pending.size != 1) delay(10) }
            val queued = rig.scope.async { runCatching { session.submit(ExecutionInput("auto", runId = RunId("b"), kind = RunKind.Chat(voice = true)), SteeringSource.None) } }
            withTimeout(10_000) { while (rig.binding.state.snapshot().pending.size != 2) delay(10) }
            chat.cancel(); queued.cancel()
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a refused prompt restores the run kind an adopted harness turn runs under") {
        val rig = Ported(server("""
elif m=='session/prompt':
    update({'sessionUpdate':'state_update','state':'running'})
    emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':-32000,'message':'busy'}})
    def later():
        import time; time.sleep(0.5)
        emit({'jsonrpc':'2.0','id':'p1','method':'session/request_permission','params':{'sessionId':'external-1','title':'One?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
    __import__('threading').Thread(target=later).start()
""".trimStart()), Files.createTempDirectory("kinuvo-acp-ported"))
        val session = rig.open(AcpExecutionFactory(Sources.system(), policy = { _, _, kind, _ -> if ((kind as? RunKind.Chat)?.voice == true) HarnessVerdict.Allow else HarnessVerdict.Ask }))
        try {
            assertFailsWith<ExecutionRejected> { session.submit(ExecutionInput("auto", runId = RunId("b"), kind = RunKind.Chat(voice = true)), SteeringSource.None) }
            withTimeout(10_000) { while (rig.binding.state.snapshot().pending.size != 1) delay(10) }
        } finally { session.close(); rig.scope.cancel() }
    }

    test("concurrent prompts run one after the other") {
        val rig = Ported(server("""
elif m=='session/prompt':
    n=globals().get('n',0)+1; globals()['n']=n
    if n==1:
        update({'sessionUpdate':'agent_message_chunk','messageId':'a','content':{'type':'text','text':'one'}})
        def late(r=r):
            import time; time.sleep(0.4)
            reply(r,{'messageId':'u'})
        __import__('threading').Thread(target=late).start()
    else: emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':-32000,'message':'busy'}})
""".trimStart()), Files.createTempDirectory("kinuvo-acp-ported"))
        val session = rig.open()
        try {
            val finished = java.util.concurrent.CopyOnWriteArrayList<String>()
            val first = rig.scope.async { session.prompt(ExecutionInput("a", runId = RunId("a"))).also { finished += "a" } }
            delay(100)
            val second = rig.scope.async { runCatching { session.prompt(ExecutionInput("b", runId = RunId("b"))) }.also { finished += "b" } }
            first.await(); second.await()
            assertEquals(listOf("a", "b"), finished.toList())
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a failed open whose loss handling throws still finishes the lane") {
        val dir = Files.createTempDirectory("kinuvo-acp-ported")
        val rig = Ported("open('" + dir.resolve("pid") + "','w').write('x')\n" + """
for line in sys.stdin:
    r=json.loads(line); m=r.get('method')
    if m=='initialize': reply(r,{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'mock','version':'1'},'capabilities':{'session':{'prompt':{}}}})
    elif m=='session/new': emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':-32000,'message':'no'}})
""", dir, publish = { event -> if (event is AgentEvent.ExecutionPhaseChanged && event.phase == ExecutionPhase.Lost) error("sink failed") })
        try {
            assertFalse(assertFails { withTimeout(10_000) { rig.open() } } is TimeoutCancellationException)
            withTimeout(10_000) { while (rig.scope.coroutineContext[Job]!!.children.any { it.isActive }) delay(20) }
        } finally { rig.scope.cancel() }
    }

    test("a close that is cancelled still closes the lane") {
        val released = CompletableDeferred<Unit>()
        val reached = CompletableDeferred<Unit>()
        val rig = Ported(server("").replace("reply(r,{'sessionId':'external-1'})", "reply(r,{'sessionId':'external-1'}); update({'sessionUpdate':'state_update','state':'running'})"),
            Files.createTempDirectory("kinuvo-acp-ported"), HarnessSink { reached.complete(Unit); try { awaitCancellation() } finally { released.complete(Unit) } })
        val session = rig.open()
        try {
            withTimeout(10_000) { reached.await() }
            val closing = rig.scope.launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
            closing.cancel()
            withTimeout(10_000) { released.await() }
        } finally { session.close(); rig.scope.cancel() }
    }

    test("a refusal that finds an interaction pending is still a rejection") {
        val rig = Ported(server("""
elif m=='session/prompt':
    update({'sessionUpdate':'state_update','state':'running'})
    emit({'jsonrpc':'2.0','id':'p1','method':'session/request_permission','params':{'sessionId':'external-1','title':'One?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
    import time; time.sleep(0.4)
    emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':-32000,'message':'busy'}})
""".trimStart()), Files.createTempDirectory("kinuvo-acp-ported"))
        val session = rig.open()
        try {
            assertFailsWith<ExecutionRejected> { withTimeout(10_000) { session.submit(ExecutionInput("hi", runId = RunId("r")), SteeringSource.None) } }
            delay(200)
            assertTrue(rig.snapshot().none { it is HarnessEvent.Output && it.runId == RunId("r") })
        } finally { session.close(); rig.scope.cancel() }
    }

    for ((name, fresh) in listOf(
        "a refusal that arrives while idle" to false,
        "a refusal that arrives after a fresh harness turn began" to true,
    )) test("$name is a rejection and the next permission asks") {
        val dir = Files.createTempDirectory("kinuvo-acp-ported")
        val rig = Ported(server("""
elif m=='session/prompt':
    import os,time
    update({'sessionUpdate':'state_update','state':'running'})
    update({'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'})
    if ${if (fresh) "True" else "False"}: update({'sessionUpdate':'state_update','state':'running'})
    while not os.path.exists('refuse'): time.sleep(0.01)
    emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':-32000,'message':'busy'}})
    update({'sessionUpdate':'state_update','state':'running'})
    emit({'jsonrpc':'2.0','id':'p1','method':'session/request_permission','params':{'sessionId':'external-1','title':'One?','options':[{'optionId':'yes','name':'Allow','kind':'allow_once'}]}})
""".trimStart()), dir)
        val session = rig.open(AcpExecutionFactory(Sources.system(), policy = { _, _, kind, _ -> if ((kind as? RunKind.Chat)?.voice == true) HarnessVerdict.Allow else HarnessVerdict.Ask }))
        try {
            val submitted = rig.scope.async { runCatching { session.submit(ExecutionInput("auto", runId = RunId("b"), kind = RunKind.Chat(voice = true)), SteeringSource.None) } }
            rig.until { events ->
                events.any { it is HarnessEvent.TurnTerminal } &&
                    (!fresh || events.filterIsInstance<HarnessEvent.TurnStarted>().any { it.runId == null })
            }
            Files.writeString(dir.resolve("refuse"), "")
            assertFailsWith<ExecutionRejected> { withTimeout(10_000) { submitted.await().getOrThrow() } }
            withTimeout(10_000) { while (rig.binding.state.snapshot().pending.size != 1) delay(10) }
        } finally { session.close(); rig.scope.cancel() }
    }

    for ((verdict, chosen, subject) in listOf(
        Triple(HarnessVerdict.Allow, "yes", "{'type':'tool_call','toolCall':{'toolCallId':'t1','rawInput':{'command':['bash','-lc','git push origin main']}}}"),
        Triple(HarnessVerdict.Deny("denied"), "no", "{'type':'command','command':'git push origin main','cwd':'/w','toolCallId':'t1'}"),
    )) test("a permission request is answered by the policy: $verdict") {
        val rig = Ported(server("""
elif m=='session/prompt':
    globals()['pr']=r
    emit({'jsonrpc':'2.0','id':'p1','method':'session/request_permission','params':{'sessionId':'external-1','title':'Push','subject':$subject,'options':[{'optionId':'yes','name':'Allow','kind':'allow_once'},{'optionId':'no','name':'Reject','kind':'reject_once'}]}})
elif r.get('id')=='p1':
    update({'sessionUpdate':'agent_message_chunk','messageId':'a','content':{'type':'text','text':'chose:'+r['result']['outcome'].get('optionId','none')}})
    reply(globals()['pr'],{'messageId':'u'})
    update({'sessionUpdate':'state_update','state':'idle','stopReason':'end_turn'})
""".trimStart()), Files.createTempDirectory("kinuvo-acp-ported"))
        val calls = mutableListOf<HarnessToolCall>()
        val session = rig.open(AcpExecutionFactory(Sources.system(), policy = { _, _, _, call -> synchronized(calls) { calls += call }; verdict }))
        try {
            withTimeout(10_000) { session.submit(ExecutionInput("push", runId = RunId("r1"), kind = RunKind.Chat()), SteeringSource.None) }
            rig.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            assertEquals(listOf(HarnessToolCall("Push", "git push origin main")), synchronized(calls) { calls.toList() })
            assertTrue(rig.snapshot().toString().contains("chose:$chosen"))
            assertTrue(rig.binding.state.snapshot().pending.isEmpty())
            val notices = rig.notices()
            assertEquals(if (verdict is HarnessVerdict.Deny) listOf("Refused a tool call: denied") else emptyList(), notices.map { it.message })
        } finally { session.close(); rig.scope.cancel() }
    }

    for (legacy in listOf(false, true)) for (denied in listOf(false, true)) test("policy applies before a run kind is known: legacy=$legacy denied=$denied") {
        val rig = Ported("""
for line in sys.stdin:
    r=json.loads(line); m=r.get('method')
    if m=='initialize': reply(r,{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'mock','version':'1'},'capabilities':{'session':{'prompt':{}}}})
    elif m=='session/new':
        reply(r,{'sessionId':'external-1'})
        update({'sessionUpdate':'state_update','state':'running'})
        emit({'jsonrpc':'2.0','id':'p1','method':'session/request_permission','params':{'sessionId':'external-1','title':'Push','subject':{'type':'command','command':'git push origin main','cwd':'/w','toolCallId':'t1'},'options':[{'optionId':'yes','name':'Allow','kind':'allow_once'},{'optionId':'no','name':'Reject','kind':'reject_once'}]}})
    elif r.get('id')=='p1':
        with open('chosen','w') as f: f.write(r['result']['outcome'].get('optionId','none'))
""", Files.createTempDirectory("kinuvo-acp-untyped"))
        val calls = mutableListOf<HarnessToolCall>()
        val factory = AcpExecutionFactory(Sources.system(), policy = { _, _, _, call ->
            synchronized(calls) { calls += call }
            if (denied) HarnessVerdict.Deny("denied") else HarnessVerdict.Allow
        })
        val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", rig.file.toString())))
        val registration = AgentRegistration(AgentId("external"), "External", "mock", cwd = rig.dir.toString())
        var session: ExecutionSession? = null
        try {
            session = withTimeout(10_000) {
                if (legacy) factory.open(config, registration, rig.binding.state, rig.binding.broker, rig.scope)
                else factory.open(config, registration, rig.binding)
            }
            if (!denied) {
                withTimeout(10_000) { while (rig.binding.state.snapshot().pending.isEmpty()) delay(10) }
                assertTrue(rig.binding.broker.answer(rig.binding.state.snapshot().pending.single().id, buildJsonObject { put("optionId", "no") }))
            }
            val chosen = rig.dir.resolve("chosen")
            withTimeout(10_000) { while (!Files.exists(chosen) || Files.size(chosen) == 0L) delay(10) }
            assertEquals("no", Files.readString(chosen))
            assertEquals(listOf(HarnessToolCall("Push", "git push origin main")), synchronized(calls) { calls.toList() })
            assertTrue(rig.binding.state.snapshot().pending.isEmpty())
            val notices = rig.notices()
            assertEquals(if (denied) listOf("Refused a tool call: denied") else emptyList(), notices.map { it.message })
        } finally { session?.close(); rig.scope.cancel() }
    }
}
