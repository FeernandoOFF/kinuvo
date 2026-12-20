package kinuvo.harness.acp

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.harness.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.*
import kotlin.test.*

private class AcpCancellationTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val AcpCancellationTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AcpCancellationTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("cancellation follows prompt dispatch without waiting for acceptance") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-acp-cancel").toFile()
                val script = dir.resolve("agent.py")
                val trace = dir.resolve("requests.txt")
                script.writeText("""
                    import sys,json
                    def emit(v): print(json.dumps(v),flush=True)
                    prompt=None
                    for line in sys.stdin:
                        r=json.loads(line); m=r.get('method')
                        with open(sys.argv[1],'a') as log: log.write(str(m)+'\n')
                        if m=='initialize': emit({'jsonrpc':'2.0','id':r['id'],'result':{'protocolVersion':2,'info':{'name':'mock','version':'1'},'capabilities':{}}})
                        elif m=='session/new': emit({'jsonrpc':'2.0','id':r['id'],'result':{'sessionId':'external'}})
                        elif m=='session/prompt': prompt=r
                        elif m=='session/cancel' and prompt:
                            emit({'jsonrpc':'2.0','id':prompt['id'],'result':{}})
                            emit({'jsonrpc':'2.0','method':'session/update','params':{'sessionId':'external','update':{'sessionUpdate':'state_update','state':'idle','stopReason':'cancelled'}}})
                """.trimIndent())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val starting = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val binding = SessionBinding.of(SessionId("local"), object : ExecutionSink {
                    override suspend fun publish(event: AgentEvent) {
                        if (event is AgentEvent.ExecutionPhaseChanged && event.phase == ExecutionPhase.Running) {
                            starting.complete(Unit)
                            release.await()
                        }
                    }
                    override suspend fun commit(entries: List<SessionEntry>) {}
                }, {}, { _, _ -> }, scope)
                val state = binding.state
                var session: ExecutionSession? = null
                try {
                    val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", script.path, trace.path)))
                    val active = AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).open(config, AgentRegistration(AgentId("a"), "Agent", "mock", cwd = dir.path), binding)
                    session = active
                    withTimeout(10_000) {
                        val prompt = async(start = CoroutineStart.UNDISPATCHED) { active.submit(ExecutionInput("wait"), SteeringSource.None) }
                        starting.await()
                        val cancel = async(start = CoroutineStart.UNDISPATCHED) { active.cancel() }
                        release.complete(Unit)
                        cancel.await()
                        prompt.await()
                        while (state.snapshot().phase != ExecutionPhase.Idle) delay(10)
                        assertEquals(listOf("session/prompt", "session/cancel"), trace.readLines().filter { it in setOf("session/prompt", "session/cancel") })
                    }
                } finally {
                    release.complete(Unit)
                    session?.close()
                    scope.cancel()
                    dir.deleteRecursively()
                }
            }
        }
    }
}
