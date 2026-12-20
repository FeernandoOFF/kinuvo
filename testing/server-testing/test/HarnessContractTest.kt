package kinuvo.testing.server

import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import kinuvo.client.KinuvoClient
import kinuvo.harness.acp.AcpExecutionFactory
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessPolicy
import kinuvo.server.execution.serverToolAgent
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.capability.CapabilitiesParams
import kinuvo.protocol.execution.ExecutionCapabilities
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionRef
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.*
import kinuvo.protocol.tool.ToolNames
import kinuvo.server.RunObserver
import kinuvo.server.execution.InboxMessage
import kinuvo.server.execution.InboxRecord
import kinuvo.server.execution.RoomInboxJournal
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.harness.awaitCondition
import kinuvo.testing.harness.awaitValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Prompts every harness under contract answers the same way: "hello" streams a reply, "slow" waits (for [Gates.hold], or
 * for a cancel), "deploy" asks for an approval and "ask" a question before replying, "fail" ends the run with an error,
 * and anything else replies [OTHER].
 */
private const val HELLO = "Hi there"
private const val SLOW = "Finally"
private const val DEPLOYED = "Deployed"
private const val NOT_DEPLOYED = "Not deployed"
private const val ANSWERED = "Thanks"
private const val OTHER = "Second done"
private const val ADJUSTED = "Adjusted"

/**
 * What a test holds back: [hold] releases a slow reply or a running tool; [looking] completes once that tool runs.
 * [calls] is where the ACP script logs its session/new, session/resume and session/prompt calls.
 */
private class Gates {
    val hold = CompletableDeferred<Unit>()
    val looking = CompletableDeferred<Unit>()
    val calls: File = File.createTempFile("kinuvo-acp-calls", ".log").apply { deleteOnExit() }
    fun calls() = calls.readLines()

    init {
        // The ACP script finishes a slow turn once this file exists.
        hold.invokeOnCompletion { File("${calls.path}.release").apply { deleteOnExit() }.createNewFile() }
    }
}

/** A deterministic ACP agent on stdio, like AcpCoordinatorTest's, that validates the answers it gets. */
private val acpScript: String by lazy {
    File.createTempFile("kinuvo-acp-contract", ".py").apply {
        deleteOnExit()
        writeText("""
            import sys,json,threading,os
            lock=threading.Lock()
            waiting={}
            cancel=threading.Event()
            counter=[0]
            known=set()
            active=set()
            def emit(v):
                with lock: print(json.dumps(v),flush=True)
            def reply(r,v): emit({'jsonrpc':'2.0','id':r['id'],'result':v})
            def fail(r,code,message): emit({'jsonrpc':'2.0','id':r['id'],'error':{'code':code,'message':message}})
            def log(kind,sid):
                with open(sys.argv[1],'a') as f: f.write('%s %s\n'%(kind,sid))
            def created():
                with open(sys.argv[1]) as f: return sum(1 for l in f if l.startswith('new '))
            def update(sid,v): emit({'jsonrpc':'2.0','method':'session/update','params':{'sessionId':sid,'update':v}})
            def ask(method,params):
                counter[0]+=1; rid='req-%d'%counter[0]; ev=threading.Event(); waiting[rid]=[ev,None]
                emit({'jsonrpc':'2.0','id':rid,'method':method,'params':params})
                while not ev.wait(0.05):
                    if cancel.is_set(): waiting.pop(rid,None); return None
                return waiting.pop(rid)[1]
            def say(sid,mid,*chunks):
                for c in chunks: update(sid,{'sessionUpdate':'agent_message_chunk','messageId':mid,'content':{'type':'text','text':c}})
            def end(sid,reason='end_turn'): active.discard(sid); update(sid,{'sessionUpdate':'state_update','state':'idle','stopReason':reason})
            def turn(sid,mid,text):
                if 'hello' in text: say(sid,mid,'Hi ','there'); end(sid)
                elif 'slow' in text:
                    while not cancel.wait(0.05):
                        if os.path.exists(sys.argv[1]+'.release'): say(sid,mid,'$SLOW'); end(sid); return
                    end(sid,'cancelled')
                elif 'deploy' in text:
                    res=ask('session/request_permission',{'sessionId':sid,'title':'Deploy',
                        'options':[{'optionId':'yes','name':'Allow','kind':'allow_once'},{'optionId':'no','name':'Deny','kind':'reject_once'}]})
                    outcome=(res or {}).get('outcome',{})
                    if cancel.is_set() or outcome.get('outcome')=='cancelled': end(sid,'cancelled'); return
                    said={'yes':'$DEPLOYED','no':'$NOT_DEPLOYED'}.get(outcome.get('optionId')) if outcome.get('outcome')=='selected' else None
                    say(sid,mid,said or 'INVALID %s'%json.dumps(res)); end(sid)
                elif 'ask' in text:
                    res=ask('elicitation/create',{'sessionId':sid,'mode':'form','message':'Limit',
                        'requestedSchema':{'type':'object','properties':{'limit':{'type':'string','title':'Limit'}},'required':['limit']}})
                    if cancel.is_set() or (res or {}).get('action') in ('decline','cancel'): end(sid,'cancelled'); return
                    ok=res is not None and res.get('action')=='accept' and res.get('content',{}).get('limit')=='3'
                    say(sid,mid,'$ANSWERED' if ok else 'INVALID %s'%json.dumps(res)); end(sid)
                elif 'fail' in text: end(sid,'refusal')
                elif 'crash' in text: os._exit(3)
                else: say(sid,mid,'$OTHER'); end(sid)
            for line in sys.stdin:
                r=json.loads(line); m=r.get('method')
                if m is None:
                    w=waiting.get(r.get('id'))
                    if w: w[1]=r.get('result'); w[0].set()
                    continue
                if m=='initialize': reply(r,{'protocolVersion':r['params']['protocolVersion'],'info':{'name':'acp-script','version':'1'},'capabilities':{'session':{'prompt':{}}}})
                elif m=='session/new': sid='acp-%d'%(created()+1); known.add(sid); log('new',sid); reply(r,{'sessionId':sid})
                elif m=='session/resume': sid=r['params']['sessionId']; known.add(sid); log('resume',sid); reply(r,{})
                elif m=='session/prompt':
                    sid=r['params']['sessionId']; text=r['params']['prompt'][-1]['text']
                    if sid not in known: fail(r,-32602,'Unknown session %s'%sid); continue
                    if sid in active: fail(r,-32000,'A turn is already running'); continue
                    cancel.clear(); active.add(sid); log('prompt',sid)
                    reply(r,{'messageId':str(r['id'])})
                    threading.Thread(target=turn,args=(sid,str(r['id']),text),daemon=True).start()
                elif m=='session/cancel': cancel.set()
                elif 'id' in r: fail(r,-32601,'Method not found: %s'%m)
        """.trimIndent())
    }.path
}

/** One harness under contract and what it legitimately offers. */
private sealed class Subject(
    val name: String, val agent: AgentId, val connectionId: String,
    val queue: Boolean, val steer: Boolean, val wake: Boolean, val separateProcess: Boolean,
    val authority: InteractionAuthority,
) {
    /** [restart] starts again on [home], whose Agents already exist; [cut] seeds a Session whose run a crash cut short. */
    abstract suspend fun start(gates: Gates, home: Path? = null, restart: Boolean = false, cut: Boolean = false): TestServer

    /** Built-in harness with the scripted model. */
    data object BuiltIn : Subject("built-in", AgentId("work"), "kinuvo", queue = true, steer = true, wake = true, separateProcess = false, authority = InteractionAuthority.Kinuvo) {
        override suspend fun start(gates: Gates, home: Path?, restart: Boolean, cut: Boolean) = TestServer.start(
            home = home,
            plugins = listOf(FakeTools(
                FakeTool("deploy", Risk.High, reason = "Pushes to production") { "deployed" },
                FakeTool("look") { gates.looking.complete(Unit); gates.hold.await(); "looked" },
            )),
            script = {
                on("child job") { reply("Child result", after = gates.hold) }
                on("hello") { reply(HELLO) }
                on("slow") { reply(SLOW, after = gates.hold) }
                on("deploy") { toolCall("deploy"); reply(DEPLOYED) }
                on("ask") { toolCall(ToolNames.ASK_USER, """{"title":"Limit","questions":[{"id":"limit","label":"Limit","kind":"text"}]}"""); reply(ANSWERED) }
                on("fail") { fail("The model broke") }
                on("steer") { toolCall("look"); reply("Not adjusted") }
                on("adjust") { reply(ADJUSTED) }
                on("spawn") { toolCall(ToolNames.AGENTS_SPAWN, """{"goal":"child job"}"""); reply("Spawned") }
                reply(OTHER)
            },
            scenario = {
                if (!restart) agent("work") { it.copy(tools = it.tools + ToolNames.ASK_USER + ToolNames.AGENTS_SPAWN) }.let { agent ->
                    if (cut) session(agent) { entry(SessionEntry.RunStarted("cut", "user", "kinuvo")); user("slow") }
                }
            },
        )
    }

    /** A real AcpExecutionFactory and AcpSession driving [acpScript] through the Server. */
    data object AcpScript : Subject("acp-script", AgentId("acp"), "acp-script", queue = true, steer = false, wake = false, separateProcess = true, authority = InteractionAuthority.Harness) {
        val python by lazy { AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).locate("python3") != null }

        override suspend fun start(gates: Gates, home: Path?, restart: Boolean, cut: Boolean) = TestServer.start(
            home = home, executionFactory = { runtime ->
                val adapter = AcpExecutionFactory(runtime.sources, policy = { registration, session, kind, call ->
                    runtime.composer.decideHarnessCall(registration.serverToolAgent(), session, kind, call)
                })
                // This script has no native tools; its only action is the permission request below.
                object : ExecutionFactory by adapter {
                    override fun gates(config: HarnessConnection, mode: String?) = HarnessGates.BuiltIn.copy(toolIdentity = false)
                }
            },
            scenario = {
                externalAgent(HarnessConnection(connectionId, "ACP script", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", acpScript, gates.calls.path))), agent.value, "ACP")
                if (cut) lostExternalSession(agent, support = ExecutionCapabilities(resume = true, cancel = true, questions = true, approvals = true), externalSessionId = "acp-lost") {
                    entry(SessionEntry.RunStarted("cut", "user", connectionId, nativeRef = "acp-lost")); user("slow")
                }
            },
        )
    }
}

private class Contract(val subject: Subject, val server: TestServer, val client: KinuvoClient, val session: SessionId, val gates: Gates) {
    val agent get() = subject.agent

    suspend fun history() = client.call(SessionOperations.History, HistoryParams(agent, session, Int.MAX_VALUE, 1_000))
    suspend fun entries() = history().map { it.entry }
    suspend fun send(text: String, delivery: SendDelivery = SendDelivery.Turn) = client.call(ChatOperations.Send, SendParams(agent, session, text, delivery = delivery))
    suspend fun ended(count: Int = 1) = until("$count run(s) to end") {
        entries().filterIsInstance<SessionEntry.RunEnded>().takeIf { it.size >= count }
    }
    /** The last run's start, once its prompt is logged too: a stop before that would drop the prompt. */
    suspend fun started() = until("a run to start") {
        val history = history()
        val start = history.indexOfLast { it.entry is SessionEntry.RunStarted }
        history.getOrNull(start)?.takeIf { history.drop(start + 1).any { it.entry is SessionEntry.UserMessage } }
    }
    suspend fun status() = client.call(SessionOperations.Get, SessionParams(agent, session)).status
    suspend fun idle() = until("idle") { status().takeIf { it == SessionStatus.Idle } }
    suspend fun assistantTexts() = entries().filterIsInstance<SessionEntry.AssistantMessage>().map { it.text }
    suspend fun snapshot() = client.call(ExecutionOperations.Snapshot, ExecutionRef(session.value))
    suspend fun pending(): PendingInteraction = until("a pending request") { snapshot().pending.firstOrNull() }

    private var subscribed = false

    /**
     * Checks [value] now and again after each event the Server sends, never between. Polling on a timer would trip the
     * Server's per-connection message limit on a slow machine, which closes the connection mid-wait.
     */
    suspend fun <T : Any> until(description: String, timeout: Duration = 10.seconds, value: suspend () -> T?): T = withContext(Dispatchers.Default) {
        if (!subscribed) { client.call(SessionOperations.Subscribe, SubscribeParams(agent, session)); subscribed = true }
        val events: SharedFlow<Any> = client.events
        withTimeoutOrNull(timeout) { events.onSubscription { emit(Unit) }.conflate().mapNotNull { value() }.first() }
            ?: throw AssertionError("Timed out after $timeout waiting for $description")
    }

    /** The ACP script reopened native session [id] with session/resume and ran the last run on it, without a new one. */
    suspend fun assertResumed(id: String) {
        assertEquals(id, entries().filterIsInstance<SessionEntry.RunStarted>().last().nativeRef)
        val calls = gates.calls()
        assertTrue("resume $id" in calls, calls.toString())
        assertEquals(listOf("new $id"), calls.filter { it.startsWith("new ") })
        assertEquals("prompt $id", calls.last())
    }

    /** Answers [request] with the option of [kind], or the question's limit of 3. */
    suspend fun answer(request: PendingInteraction, kind: String = "allow_once") = client.call(SessionOperations.Respond, RespondParams(session, request.id, when (request) {
        is PendingInteraction.HarnessApproval -> InteractionAnswer.Harness(buildJsonObject { put("optionId", request.options.first { it.kind == kind }.id) })
        is PendingInteraction.Questions -> InteractionAnswer.Questions(mapOf("limit" to listOf("3")))
        else -> error("Unexpected request $request")
    }))
}

private suspend fun Subject.contract(gates: Gates = Gates(), body: suspend Contract.() -> Unit) {
    val server = start(gates)
    server.use {
        withContext(Dispatchers.Default) {
            val client = server.client().also { it.connect() }
            val session = client.call(SessionOperations.Create, AgentRef(agent)).id
            try { Contract(this@contract, server, client, session, gates).body() } finally { gates.hold.complete(Unit) }
        }
    }
}

private fun <T> List<T>.indexOfOnly(predicate: (T) -> Boolean) = indexOfFirst(predicate).also { assertTrue(it >= 0, "missing in $this") }

/**
 * The Session-level behaviour every harness owes a client, seen only through the Session log, the wire and public
 * snapshots. Where harnesses differ today the current behaviour is asserted and marked `differs:` for the shared runner.
 */
val HarnessContractTest by testSuite(testConfig = TestConfig.testScope(false)) {
    for (subject in listOf(Subject.BuiltIn, Subject.AcpScript)) testSuite(subject.name, testConfig = if (subject != Subject.AcpScript || Subject.AcpScript.python) TestConfig else TestConfig.disable()) {
        fun only(supported: Boolean) = if (supported) TestConfig.testScope(true) else TestConfig.disable()

        test("advertises exactly its delivery capabilities", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                val capabilities = client.call(SessionOperations.Capabilities, CapabilitiesParams(agent, session))
                assertEquals(subject.queue to subject.steer, capabilities.queue to capabilities.steer)
            }
        }

        test("without steer, a Steer or a Turn sent while running queues behind the run", testConfig = only(subject.queue && !subject.steer)) {
            subject.contract {
                send("slow"); started()
                assertTrue(send("adjust", SendDelivery.Steer).queued)
                assertTrue(send("second").queued)
                gates.hold.complete(Unit)
                val runs = ended(3)
                assertEquals(List(3) { RunEndOutcome.Completed }, runs.map { it.outcome })
                val entries = entries()
                val starts = entries.withIndex().filter { it.value is SessionEntry.RunStarted }.map { it.index }
                assertTrue(starts.zip(runs.map(entries::indexOf)).zipWithNext().all { (a, b) -> a.second < b.first }, "runs overlap: $entries")
                assertEquals(listOf(SLOW, OTHER, OTHER), assistantTexts())
            }
        }

        test("a plain turn streams its reply inside its run", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("hello")
                val ended = ended().single()
                idle()
                val entries = entries()
                val started = entries.filterIsInstance<SessionEntry.RunStarted>().single()
                assertEquals(listOf("user", subject.connectionId), listOf(started.kind, started.connectionId))
                if (subject == Subject.BuiltIn) assertNull(started.nativeRef) else assertEquals("acp-1", started.nativeRef)
                assertEquals(started.runId to RunEndOutcome.Completed, ended.runId to ended.outcome)
                assertEquals(started.nativeRef, ended.nativeRef)
                val reply = entries.indexOfOnly { it is SessionEntry.AssistantMessage && it.text == HELLO }
                assertTrue(entries.indexOf(started) < reply && reply < entries.indexOf(ended), entries.toString())
            }
        }

        test("a cancelled turn ends Cancelled and the Session goes idle", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("slow"); started()
                client.call(ChatOperations.Stop, StopParams(session))
                assertEquals(RunEndOutcome.Cancelled, ended().single().outcome)
                idle()
                assertFalse(SLOW in assistantTexts())
                send("hello")
                assertEquals(RunEndOutcome.Completed, ended(2).last().outcome)
                assertTrue(HELLO in assistantTexts())
            }
        }

        test("an approval is decided once, logged before the run resumes", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("deploy")
                val request = assertIs<PendingInteraction.HarnessApproval>(pending())
                val answers = coroutineScope { (1..3).map { async { runCatching { answer(request) }.getOrDefault(false) } }.awaitAll() }
                assertEquals(1, answers.count { it })
                assertEquals(RunEndOutcome.Completed, ended().single().outcome)
                assertFalse(runCatching { answer(request) }.getOrDefault(false))
                val entries = entries()
                val decision = entries.filterIsInstance<SessionEntry.InteractionResolved>().single()
                assertEquals(listOf<Any?>(request.id.value, subject.authority), listOf(decision.requestId, decision.authority))
                assertEquals(DecisionKind.AllowOnce, decision.kind)
                assertEquals(if (subject == Subject.BuiltIn) "allow_once" else "yes", decision.decision)
                assertNotNull(decision.answeredBy)
                assertTrue(entries.indexOf(decision) < entries.indexOfOnly { it is SessionEntry.AssistantMessage && it.text == DEPLOYED })
                if (subject == Subject.BuiltIn) {
                    val result = entries.filterIsInstance<SessionEntry.ToolResult>().single()
                    assertEquals("deployed" to false, result.output to result.isError)
                    assertTrue(entries.indexOf(decision) < entries.indexOf(result))
                }
            }
        }

        test("a denied approval is logged and the run goes on without the action", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("deploy")
                assertTrue(answer(pending(), "reject_once"))
                assertEquals(RunEndOutcome.Completed, ended().single().outcome)
                val entries = entries()
                val decision = entries.filterIsInstance<SessionEntry.InteractionResolved>().single()
                assertEquals(DecisionKind.RejectOnce, decision.kind)
                assertEquals(if (subject == Subject.BuiltIn) "deny" else "no", decision.decision)
                // differs: the built-in harness reports the denial to the model as a failed tool; an external harness gets the option and decides.
                if (subject == Subject.BuiltIn) {
                    val result = entries.filterIsInstance<SessionEntry.ToolResult>().single()
                    assertTrue(result.isError)
                    assertTrue(entries.indexOf(decision) < entries.indexOf(result))
                } else assertEquals(listOf(NOT_DEPLOYED), assistantTexts())
            }
        }

        test("an answered question is logged once and the run continues", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("ask")
                val request = assertIs<PendingInteraction.Questions>(pending())
                assertTrue(answer(request))
                assertEquals(RunEndOutcome.Completed, ended().single().outcome)
                val entries = entries()
                val decision = entries.filterIsInstance<SessionEntry.InteractionResolved>().single()
                // Kinuvo asks every question, whichever harness raised it.
                assertEquals(listOf<Any?>(request.id.value, InteractionAuthority.Kinuvo), listOf(decision.requestId, decision.authority))
                assertTrue(entries.indexOf(decision) < entries.indexOfOnly { it is SessionEntry.AssistantMessage && it.text == ANSWERED })
                if (subject == Subject.BuiltIn) {
                    val result = entries.filterIsInstance<SessionEntry.ToolResult>().single()
                    assertTrue("3" in result.output, result.output)
                    assertTrue(entries.indexOf(decision) < entries.indexOf(result))
                }
            }
        }

        test("a stopped run fires the cancelled observer and RunFinished(cancelled) for every harness", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                val cancelled = mutableListOf<SessionId>()
                val ended = mutableListOf<Boolean>()
                val finished = mutableListOf<Boolean>()
                server.runtime.runObservers.register(object : RunObserver {
                    override suspend fun cancelled(session: SessionId) { synchronized(cancelled) { cancelled += session } }
                    override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) { synchronized(ended) { ended += cancelled } }
                })
                server.harness.log.onEvent { _, id, event -> if (id == session && event is AgentEvent.RunFinished) synchronized(finished) { finished += event.cancelled } }
                send("slow"); started()
                client.call(ChatOperations.Stop, StopParams(session))
                assertEquals(RunEndOutcome.Cancelled, ended().single().outcome)
                idle()
                assertEquals(listOf(session), synchronized(cancelled) { cancelled.toList() })
                assertEquals(listOf(true), synchronized(ended) { ended.toList() })
                assertEquals(listOf(true), synchronized(finished) { finished.toList() })
            }
        }

        test("stop while an approval waits clears it and cancels the run", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("deploy")
                val request = pending()
                client.call(ChatOperations.Stop, StopParams(session))
                assertEquals(RunEndOutcome.Cancelled, ended().single().outcome)
                idle()
                assertTrue(snapshot().pending.isEmpty())
                assertFalse(runCatching { answer(request) }.getOrDefault(false))
                // Nobody allowed or denied it; a cancelled resolution may be logged.
                val decided = setOf("allow_once", "allow_session", "always_allow", "deny", "yes", "no")
                assertTrue(entries().filterIsInstance<SessionEntry.InteractionResolved>().none { it.decision in decided })
            }
        }

        test("a failed run ends Failed with its message and the next message works", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("fail")
                val failed = assertIs<RunEndOutcome.Failed>(ended().single().outcome)
                assertTrue(failed.message.isNotBlank())
                idle()
                send("hello")
                assertEquals(RunEndOutcome.Completed, ended(2).last().outcome)
                assertTrue(HELLO in assistantTexts())
            }
        }

        test("a lost harness process ends the run Failed and the Session resumes", testConfig = only(subject.separateProcess)) {
            subject.contract {
                send("crash")
                assertEquals(RunEndOutcome.Failed("Harness connection lost"), ended().single().outcome)
                client.call(ExecutionOperations.Resume, ExecutionRef(session.value))
                send("hello")
                assertEquals(RunEndOutcome.Completed, ended(2).last().outcome)
                assertResumed("acp-1")
            }
        }

        test("a message queued while busy runs after the first run ends", testConfig = only(subject.queue)) {
            subject.contract {
                send("slow"); started()
                send("second", SendDelivery.Queue)
                gates.hold.complete(Unit)
                val runs = ended(2)
                assertEquals(listOf(RunEndOutcome.Completed, RunEndOutcome.Completed), runs.map { it.outcome })
                val entries = entries()
                val firstEnd = entries.indexOf(runs[0])
                val secondStart = entries.withIndex().filter { it.value is SessionEntry.RunStarted }.map { it.index }.last()
                assertTrue(firstEnd < secondStart, "runs overlap: $entries")
                assertEquals(listOf(SLOW, OTHER), assistantTexts())
            }
        }

        test("a steer joins the run in flight before its next model request", testConfig = only(subject.steer)) {
            subject.contract {
                send("steer")
                withTimeout(10.seconds) { gates.looking.await() }
                send("adjust", SendDelivery.Steer)
                gates.hold.complete(Unit)
                assertEquals(RunEndOutcome.Completed, ended().single().outcome)
                idle()
                val entries = entries()
                assertEquals(1, entries.count { it is SessionEntry.RunStarted })
                val adjust = entries.indexOfOnly { it is SessionEntry.UserMessage && it.text == "adjust" }
                assertTrue(entries.indexOfOnly { it is SessionEntry.ToolResult && it.output == "looked" } < adjust)
                assertTrue(adjust < entries.indexOfOnly { it is SessionEntry.AssistantMessage && it.text == ADJUSTED })
                assertTrue(entries.none { it is SessionEntry.AssistantMessage && it.text == "Not adjusted" })
            }
        }

        test("a Sub-agent's result wakes its parent in a wake run", testConfig = only(subject.wake)) {
            subject.contract {
                send("spawn")
                assertTrue(answer(pending()))
                // The child answers only once the parent's run has ended, so its result must come back in a wake run.
                ended()
                gates.hold.complete(Unit)
                val runs = until("the wake run to end") {
                    entries().filterIsInstance<SessionEntry.RunEnded>().takeIf { it.size >= 2 }
                }
                assertEquals(listOf(RunEndOutcome.Completed, RunEndOutcome.Completed), runs.map { it.outcome })
                val entries = entries()
                assertEquals(listOf("user", "wake"), entries.filterIsInstance<SessionEntry.RunStarted>().map { it.kind })
                val report = entries.indexOfOnly { it is SessionEntry.ToolReport && "Child result" in it.content }
                val reply = entries.withIndex().first { it.index > report && it.value is SessionEntry.AssistantMessage }.index
                assertTrue(entries.indexOf(runs[0]) < report && report < reply, entries.toString())
                assertTrue(server.script.prompts.any { prompt -> prompt.messages.any { "spawn" in it.textContent() } && prompt.messages.any { "Child result" in it.textContent() } })
            }
        }

        // Not covered: a Workflow approval needs a Workflow definition and the Workflows plugin; no cheap public path yet.

        test("a reconnecting client catches up from the run's start without gaps", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("deploy")
                val request = pending()
                val from = history().last { it.entry is SessionEntry.RunStarted }.seq
                val other = server.client("other").also { it.connect() }
                val frames = mutableListOf<SessionChange>()
                coroutineScope {
                    val watching = launch(start = CoroutineStart.UNDISPATCHED) {
                        other.events(SessionOperations.Updates).filter { it.sessionId == session }.collect { synchronized(frames) { frames += it.change } }
                    }
                    other.call(SessionOperations.Subscribe, SubscribeParams(agent, session, after = from))
                    val snapshot = awaitValue("the snapshot", 5.seconds) { synchronized(frames) { frames.filterIsInstance<SessionChange.Snapshot>().firstOrNull() } }.snapshot
                    assertEquals(listOf(request.id), snapshot.state.pending.map { it.id })
                    assertTrue(answer(request))
                    ended()
                    val last = history().last().seq
                    awaitCondition("the live stream to reach the end", 5.seconds) { synchronized(frames) { (seqs(frames).lastOrNull() ?: -1) >= last } }
                    watching.cancel()
                }
                other.close()
                // Like the client, keep the first copy of each seq; overlap between snapshot and live frames is allowed.
                val received = synchronized(frames) { (seqs(frames) zip entriesOf(frames)).distinctBy { it.first } }
                assertEquals(received.map { it.first }, (received.first().first..received.last().first).toList(), "gaps or out of order")
                assertTrue(received.first().first <= from + 1)
                val saved = history().associate { it.seq to it.entry }
                assertEquals(saved.filterKeys { it in received.first().first..received.last().first }.toList(), received)
            }
        }

        test("a run cut by a crash is sealed as interrupted before the next run", testConfig = TestConfig.testScope(true)) {
            val gates = Gates()
            val server = subject.start(gates, cut = true)
            server.use {
                withContext(Dispatchers.Default) {
                    val client = server.client().also { it.connect() }
                    val session = client.call(SessionOperations.List, SessionsParams(subject.agent)).sessions.single().id
                    Contract(subject, server, client, session, gates).run {
                        assertEquals("cut" to RunEndOutcome.Failed("interrupted"), ended().single().let { it.runId to it.outcome })
                        send("hello")
                        assertEquals(RunEndOutcome.Completed, ended(2).last().outcome)
                        val entries = entries()
                        val seal = entries.indexOfOnly { it is SessionEntry.RunEnded && it.runId == "cut" }
                        assertTrue(seal < entries.indexOfLast { it is SessionEntry.RunStarted })
                        assertTrue(HELLO in assistantTexts())
                        if (subject == Subject.AcpScript) {
                            assertEquals("acp-lost", entries.filterIsInstance<SessionEntry.RunStarted>().last().nativeRef)
                            assertEquals(listOf("resume acp-lost", "prompt acp-lost"), gates.calls())
                        }
                    }
                }
            }
        }

        test("a graceful restart mid-run ends the run and the Session works again", testConfig = TestConfig.testScope(true)) {
            TemporaryDirectories().use { directories ->
                val home = Path(directories.create("kinuvo-contract-restart").toString())
                val gates = Gates()
                val session = subject.start(gates, home).use { server ->
                    withContext(Dispatchers.Default) {
                        val client = server.client().also { it.connect() }
                        val session = client.call(SessionOperations.Create, AgentRef(subject.agent)).id
                        Contract(subject, server, client, session, gates).run { send("slow"); started() }
                        session
                    }
                }
                subject.start(gates, home, restart = true).use { server ->
                    withContext(Dispatchers.Default) {
                        val client = server.client().also { it.connect() }
                        Contract(subject, server, client, session, gates).run {
                            assertEquals(RunEndOutcome.Cancelled, ended().single().outcome)
                            send("hello")
                            assertEquals(RunEndOutcome.Completed, ended(2).last().outcome)
                            if (subject == Subject.AcpScript) assertResumed("acp-1")
                        }
                    }
                }
            }
        }

        test("a queued message survives a restart and is delivered after it", testConfig = only(subject.queue)) {
            subject.restarting(before = {
                send("slow"); started()
                send("second", SendDelivery.Queue)
            }) {
                ended()
                assertEquals(RunEndOutcome.Completed, ended(2).last().outcome)
                val entries = entries()
                assertTrue(entries.indexOf(entries.filterIsInstance<SessionEntry.RunEnded>().first()) < entries.indexOfOnly { it is SessionEntry.UserMessage && it.text == "second" })
                assertEquals(listOf(OTHER), assistantTexts())
            }
        }

        test("a cancelled queued message stays gone after a restart", testConfig = only(subject.queue)) {
            subject.restarting(before = {
                send("slow"); started()
                val queued = send("second", SendDelivery.Queue)
                client.call(ChatOperations.CancelQueued, CancelQueuedParams(agent, session, queued.runId.value))
            }) {
                ended()
                send("hello")
                assertEquals(RunEndOutcome.Completed, ended(2).last().outcome)
                assertTrue(entries().none { it is SessionEntry.UserMessage && it.text == "second" })
                assertEquals(2, entries().count { it is SessionEntry.RunStarted })
            }
        }

        test("a stopped Session keeps its queue paused after a restart until a turn resumes it", testConfig = only(subject.queue)) {
            subject.restarting(before = {
                send("slow"); started()
                send("second", SendDelivery.Queue)
                client.call(ChatOperations.Stop, StopParams(session))
                ended()
            }) {
                ended()
                delay(500)
                assertTrue(entries().none { it is SessionEntry.UserMessage && it.text == "second" })
                send("hello")
                ended(3)
                val texts = entries().filterIsInstance<SessionEntry.UserMessage>().map { it.text }
                assertEquals(listOf("slow", "hello", "second"), texts)
            }
        }

        test("a queued message a crash cut off mid-delivery is delivered once", testConfig = only(subject.queue)) {
            var slow: RunId? = null
            var second: RunId? = null
            subject.restarting(before = {
                slow = send("slow").runId; started()
                second = send("second", SendDelivery.Queue).runId
            }, between = { home, session ->
                // As if the Server died after claiming both: "slow" reached its run, "second" never did.
                val journal = RoomInboxJournal(TestServer.sharedDatabase(home))
                val record = journal.load().single()
                val claim = { id: RunId, text: String -> InboxMessage(id.value, SendParams(subject.agent, session, text), "User", claimed = true) }
                journal.save(record.copy(queued = listOf(claim(slow!!, "slow"), claim(second!!, "second"))))
            }) {
                ended()
                assertEquals(RunEndOutcome.Completed, ended(2).last().outcome)
                delay(300)
                val texts = entries().filterIsInstance<SessionEntry.UserMessage>().map { it.text }
                assertEquals(listOf("slow", "second"), texts)
            }
        }

        test("a queued message next to an orphaned tool call runs after startup recovery, not sealed by it", testConfig = only(subject == Subject.BuiltIn)) {
            TemporaryDirectories().use { directories ->
                val home = Path(directories.create("kinuvo-contract-orphan").toString())
                var session: SessionId? = null
                TestServer.start(home = home, script = { reply(HELLO) }, scenario = {
                    val agent = agent("work")
                    session = session(agent) {
                        entry(SessionEntry.RunStarted("cut", "user", "kinuvo")); user("deploy")
                        entry(SessionEntry.ToolCall(ToolCallId("orphan"), "deploy", "{}"))
                    }.id
                    RoomInboxJournal(TestServer.sharedDatabase(home)).save(InboxRecord(agent.id, session!!, listOf(InboxMessage("queued", SendParams(agent.id, session, "hello"), "User"))))
                }).use { server ->
                    withContext(Dispatchers.Default) {
                        Contract(subject, server, server.client().also { it.connect() }, session!!, Gates()).run {
                            val ends = ended(2)
                            assertEquals(listOf(RunEndOutcome.Failed("interrupted"), RunEndOutcome.Completed), ends.map { it.outcome })
                            assertEquals("cut", ends.first().runId)
                            assertEquals("queued", entries().filterIsInstance<SessionEntry.UserMessage>().last().submissionId)
                            assertTrue(entries().any { it is SessionEntry.ToolResult && it.id == ToolCallId("orphan") && it.isError })
                            assertEquals(listOf(HELLO), assistantTexts())
                        }
                    }
                }
            }
        }
    }
}

/** Runs [before] on a Server, stops it gracefully, edits its [home] in [between], and runs [after] on one started again on it. */
private suspend fun Subject.restarting(before: suspend Contract.() -> Unit, between: suspend (home: Path, SessionId) -> Unit = { _, _ -> }, after: suspend Contract.() -> Unit) = TemporaryDirectories().use { directories ->
    val home = Path(directories.create("kinuvo-contract-restart").toString())
    val gates = Gates()
    val session = start(gates, home).use { server ->
        withContext(Dispatchers.Default) {
            val client = server.client().also { it.connect() }
            val session = client.call(SessionOperations.Create, AgentRef(agent)).id
            Contract(this@restarting, server, client, session, gates).before()
            session
        }
    }
    between(home, session)
    start(gates, home, restart = true).use { server ->
        withContext(Dispatchers.Default) {
            Contract(this@restarting, server, server.client().also { it.connect() }, session, gates).after()
        }
    }
}

/** The positions of the persisted entries in [frames], whether sent one by one, in a snapshot or batched. */
private fun seqs(frames: List<SessionChange>): List<Int> = frames.flatMap { change ->
    when (change) {
        is SessionChange.Snapshot -> change.snapshot.entries.indices.map { change.snapshot.firstSeq + it }
        is SessionChange.Continued -> change.entries.indices.map { change.firstSeq + it }
        is SessionChange.Entry -> listOf(change.seq)
        else -> emptyList()
    }
}

private fun entriesOf(frames: List<SessionChange>): List<SessionEntry> = frames.flatMap { change ->
    when (change) {
        is SessionChange.Snapshot -> change.snapshot.entries
        is SessionChange.Continued -> change.entries
        is SessionChange.Entry -> listOf(change.entry)
        else -> emptyList()
    }
}
