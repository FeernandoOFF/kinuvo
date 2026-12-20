@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.harness.acp

import kinuvo.sources.system
import kinuvo.sources.Sources
import kinuvo.harness.acp.AcpReducerTestFixture.Recording

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import com.agentclientprotocol.model.v2.SessionUpdate

import java.util.Base64

import kinuvo.harness.*
import kinuvo.protocol.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.testing.harness.TemporaryDirectories
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

private class AcpReducerTestFixture {
    class Recording : ExecutionSink {
        val events = mutableListOf<AgentEvent>()
        val batches = mutableListOf<List<SessionEntry>>()
        val order = mutableListOf<String>()
        override suspend fun publish(event: AgentEvent) { events += event; order += event::class.simpleName.orEmpty() }
        override suspend fun commit(entries: List<SessionEntry>) { batches += entries; order += "commit" }
    }
    fun raw(json: String) = ProtocolJson.parseToJsonElement(json).jsonObject

    fun mediaUpdate(index: Int, bytes: ByteArray = "output $index".toByteArray()) = buildJsonObject {
        put("sessionUpdate", "tool_call_update")
        put("toolCallId", "t$index")
        put("status", "completed")
        putJsonObject("content") {
            put("type", "resource")
            putJsonObject("resource") {
                put("mimeType", "text/plain")
                put("blob", Base64.getEncoder().encodeToString(bytes))
            }
        }
    }
}

val AcpReducerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AcpReducerTestFixture() } asContextForEach {
        test("retry of rejected first prompt still carries instructions") {
            with(it) {
                TemporaryDirectories().use { directories ->
                    val dir = directories.create("kinuvo-acp-rejection").toFile()
                    val script = dir.resolve("agent.py")
                    script.writeText("""
                        import json,sys
                        prompts=0
                        for line in sys.stdin:
                            r=json.loads(line)
                            response={'jsonrpc':'2.0','id':r.get('id')}
                            method=r.get('method')
                            if method=='initialize':
                                response['result']={'protocolVersion':2,'info':{'name':'mock','version':'1'},'capabilities':{}}
                            elif method=='session/new':
                                response['result']={'sessionId':'external'}
                            elif method=='session/prompt':
                                prompts+=1
                                if prompts==1: response['error']={'code':-32000,'message':'Rejected'}
                                else: response['result']={'messageId':r['params']['prompt'][0]['text']}
                            else: continue
                            print(json.dumps(response),flush=True)
                    """.trimIndent())
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    try {
                        withTimeout(10_000) {
                            val binding = SessionBinding.of(SessionId("local"), Recording(), {}, { _, _ -> }, scope)
                            val config = HarnessConnection("mock", "Mock", ExecutionConnection.Acp(listOf("/usr/bin/env", "python3", script.path)))
                            val session = AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).open(config, AgentRegistration(AgentId("a"), "Agent", "mock", cwd = dir.path), binding)
                            try {
                                val input = ExecutionInput("work", instructions = "context")
                                assertFailsWith<ExecutionRejected> { session.submit(input, SteeringSource.None) }
                                assertEquals("<kinuvo_context>\ncontext\n</kinuvo_context>", session.submit(input, SteeringSource.None).messageId)
                            } finally { session.close() }
                        }
                    } finally { scope.cancel() }
                }
            }
        }

        test("kinuvo tool update makes rejection uncertain without echoing the tool") {
            with(it) {
                val sink = Recording()
                val reducer = AcpReducer(ExecutionState(SessionId("s"), sink = sink))
                reducer.submitted()
                reducer.update(raw("""{"sessionUpdate":"tool_call","toolCallId":"t","title":"mcp__kinuvo__notes_create","status":"in_progress"}"""))
                assertFalse(reducer.rejected())
                assertTrue(sink.batches.isEmpty())
            }
        }

        test("server tool start makes rejection uncertain even without an acp update") {
            with(it) {
                val state = ExecutionState(SessionId("s"), sink = Recording())
                val reducer = AcpReducer(state)
                state.begin()
                reducer.submitted()
                state.boundSink().publish(AgentEvent.ToolCallStart(ToolCallId("t"), "notes_create", "{}"))
                assertFalse(reducer.rejected())
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle"}"""))
                state.begin()
                reducer.submitted()
                assertTrue(reducer.rejected())
            }
        }

        test("interleaving typed tools commit before completion and no echo") {
            with(it) {
                val sink = Recording()
                val state = ExecutionState(SessionId("s"), generation = "g", sink = sink)
                val reducer = AcpReducer(state)
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle"}"""))
                assertTrue(sink.events.isEmpty())
                reducer.submitted()
                reducer.update(raw("""{"sessionUpdate":"user_message","messageId":"echo","content":[{"type":"text","text":"same"}]}"""))
                reducer.update(raw("""{"sessionUpdate":"agent_message_chunk","messageId":"m","content":{"type":"text","text":"one"}}"""))
                reducer.update(raw("""{"sessionUpdate":"agent_thought_chunk","messageId":"m","content":{"type":"text","text":"why"}}"""))
                reducer.update(raw("""{"sessionUpdate":"tool_call_update","toolCallId":"t","title":"Read","rawInput":{"path":"x"}}"""))
                reducer.update(raw("""{"sessionUpdate":"tool_call_update","toolCallId":"t","status":"completed","rawOutput":"done"}"""))
                reducer.update(raw("""{"sessionUpdate":"agent_message_chunk","messageId":"m","content":{"type":"text","text":" two"}}"""))
                assertTrue(sink.batches.isEmpty())
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle","stopReason":"end_turn"}"""))
                val batch = sink.batches.single()
                assertEquals(listOf("assistant", "reasoning", "tool_call", "tool_result"), batch.map { it.identity()!!.type })
                assertEquals("one two", (batch.first() as SessionEntry.AssistantMessage).text)
                assertEquals("g:1:t", (batch[2] as SessionEntry.ToolCall).id.value)
                assertTrue(sink.order.indexOf("commit") < sink.order.indexOf("RunFinished"))
                assertTrue(state.live().entries.isEmpty())
                reducer.update(raw("""{"sessionUpdate":"agent_message","messageId":"m","content":[]}"""))
                assertEquals("unsupported_history_change", (sink.batches.last().single() as SessionEntry.Notice).code)
                reducer.submitted()
                reducer.update(raw("""{"sessionUpdate":"agent_message_chunk","messageId":"m","content":{"type":"text","text":"new"}}"""))
                assertEquals("g:2:m", state.live().entries.single().identity()!!.id)
            }
        }

        test("tool kind, files and exit code are kept and compaction is noted") {
            with(it) {
                val sink = Recording()
                val reducer = AcpReducer(ExecutionState(SessionId("s"), generation = "g", sink = sink))
                reducer.submitted()
                reducer.update(raw("""{"sessionUpdate":"tool_call","toolCallId":"t","title":"make","kind":"execute","locations":[{"path":"/w/Makefile"}]}"""))
                reducer.update(raw("""{"sessionUpdate":"tool_call_update","toolCallId":"t","status":"failed","rawOutput":{"exit_code":2}}"""))
                reducer.update(raw("""{"sessionUpdate":"compaction_update","compactionId":"c","status":"completed"}"""))
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle","stopReason":"end_turn"}"""))
                val batch = sink.batches.single()
                val result = batch.filterIsInstance<SessionEntry.ToolResult>().single()
                assertEquals(ToolKind.Execute, result.kind)
                assertEquals(2, result.exitCode)
                assertEquals(listOf("/w/Makefile"), batch.filterIsInstance<SessionEntry.ToolCall>().single().files)
                assertEquals("harness_compacted", batch.filterIsInstance<SessionEntry.Notice>().single().code)
            }
        }

        test("claude reports exit codes through terminals in v2 and terminal_exit in v1") {
            with(it) {
                val sink = Recording()
                val reducer = AcpReducer(ExecutionState(SessionId("s"), generation = "g", sink = sink))
                reducer.submitted()
                reducer.update(raw("""{"sessionUpdate":"tool_call","toolCallId":"a","title":"ls","kind":"execute","content":[{"type":"terminal","terminalId":"a"}]}"""))
                reducer.update(raw("""{"sessionUpdate":"tool_call_update","toolCallId":"a","status":"failed","content":[{"type":"terminal","terminalId":"a"}]}"""))
                reducer.update(raw("""{"sessionUpdate":"terminal_update","terminalId":"a","exitStatus":{"exitCode":3}}"""))
                reducer.update(raw("""{"sessionUpdate":"tool_call_update","toolCallId":"b","title":"make","kind":"execute","status":"completed","rawOutput":"ok","_meta":{"terminal_exit":{"terminal_id":"b","exit_code":0,"signal":null}}}"""))
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle","stopReason":"end_turn"}"""))
                val results = sink.batches.single().filterIsInstance<SessionEntry.ToolResult>().associate { it.id.value to it.exitCode }
                assertEquals(mapOf("g:1:a" to 3, "g:1:b" to 0), results)
            }
        }

        test("kinuvo mcp calls and their followup updates are omitted") {
            with(it) {
                val sink = Recording()
                val reducer = AcpReducer(ExecutionState(SessionId("s"), sink = sink))
                reducer.submitted()
                val shapes = listOf(
                    """"title":"Browser open","rawInput":{"server":"kinuvo","tool":"browser_open"}""",
                    """"title":"mcp__kinuvo__browser_open"""",
                    """"title":"mcp.kinuvo.browser_open"""",
                    """"rawInput":{"serverName":"kinuvo","toolName":"browser_open"}""",
                )
                for ((index, fields) in shapes.withIndex()) {
                    reducer.update(raw("""{"sessionUpdate":"tool_call","toolCallId":"$index",$fields}"""))
                    reducer.update(raw("""{"sessionUpdate":"tool_call_update","toolCallId":"$index","status":"completed","rawOutput":"echo"}"""))
                }
                assertTrue(sink.events.none { it is AgentEvent.ExecutionEntryChanged })
                reducer.update(raw("""{"sessionUpdate":"tool_call","toolCallId":"private","title":"mcp__other__browser_open"}"""))
                reducer.update(raw("""{"sessionUpdate":"tool_call_update","toolCallId":"private","status":"completed","rawOutput":"kept"}"""))
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle","stopReason":"end_turn"}"""))
                assertEquals("mcp__other__browser_open", sink.batches.single().filterIsInstance<SessionEntry.ToolCall>().single().name)
                assertEquals("kept", sink.batches.single().filterIsInstance<SessionEntry.ToolResult>().single().output)
            }
        }

        test("plan updates replace the checklist within each turn") {
            with(it) {
                val sink = Recording()
                val state = ExecutionState(SessionId("s"), sink = sink)
                val reducer = AcpReducer(state)
                reducer.submitted()
                suspend fun plan(entries: String) {
                    val wire = raw("""{"sessionUpdate":"plan_update","plan":{"type":"items","planId":"p","entries":$entries}}""")
                    val update = assertIs<SessionUpdate.PlanUpdate>(ProtocolJson.decodeFromJsonElement(SessionUpdate.serializer(), wire))
                    reducer.update(ProtocolJson.encodeToJsonElement(SessionUpdate.serializer(), update).jsonObject)
                }
                plan("""[{"content":"Read","priority":"medium","status":"in_progress"},{"content":"Write","priority":"medium","status":"pending"}]""")
                val first = assertIs<SessionEntry.ToolResult>(state.live().entries.single())
                assertEquals("Plan", first.name)
                assertEquals("- [ ] Read (in progress)\n- [ ] Write", first.output)
                plan("""[{"content":"Read","priority":"medium","status":"completed"},{"content":"Write","priority":"medium","status":"in_progress"}]""")
                val updated = assertIs<SessionEntry.ToolResult>(state.live().entries.single())
                assertEquals(first.id, updated.id)
                assertEquals("- [x] Read\n- [ ] Write (in progress)", updated.output)
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle","stopReason":"end_turn"}"""))
                assertEquals(listOf(updated), sink.batches.single())
                assertTrue(state.live().entries.isEmpty())
                reducer.submitted()
                plan("""[{"content":"Verify","priority":"medium","status":"pending"}]""")
                assertNotEquals(first.id, assertIs<SessionEntry.ToolResult>(state.live().entries.single()).id)
            }
        }

        test("cancellation commits interrupted draft and loss never finishes") {
            with(it) {
                val sink = Recording(); val state = ExecutionState(SessionId("s"), sink = sink)
                val reducer = AcpReducer(state); val broker = ExecutionBroker(state)
                reducer.submitted()
                reducer.update(raw("""{"sessionUpdate":"agent_message_chunk","messageId":"m","content":{"type":"text","text":"draft"}}"""))
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle","stopReason":"cancelled"}"""))
                assertEquals(1, (sink.batches.single().single() as SessionEntry.Notice).draft.size)
                assertTrue(sink.events.filterIsInstance<AgentEvent.RunFinished>().single().cancelled)
                reducer.submitted()
                reducer.update(raw("""{"sessionUpdate":"agent_message_chunk","messageId":"n","content":{"type":"text","text":"lost"}}"""))
                reducer.lost(broker::lost)
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle"}"""))
                assertEquals(ExecutionPhase.Lost, state.snapshot().phase)
                assertEquals(1, state.live().entries.size)
                assertEquals(1, sink.batches.size)
            }
        }

        test("unsupported or mismatched media is dropped with notice") {
            with(it) {
                var writes = 0
                val sink = Recording()
                val reducer = AcpReducer(ExecutionState(SessionId("s"), sink = sink)) { data -> writes++; data.attachment }
                reducer.submitted()
                for (mime in listOf("image/png", "application/octet-stream")) {
                    reducer.update(raw("""{"sessionUpdate":"agent_message_chunk","messageId":"m","content":{"type":"image","mimeType":"$mime","data":"AA=="}}"""))
                }
                assertEquals(0, writes)
                assertTrue(sink.events.filterIsInstance<AgentEvent.ExecutionEntryChanged>().any {
                    (it.entry as? SessionEntry.Notice)?.code == "invalid_output_media"
                })
            }
        }

        test("media budget resets across runs and replay does not persist again") {
            with(it) {
                val sink = Recording()
                var writes = 0
                val reducer = AcpReducer(ExecutionState(SessionId("s"), sink = sink)) { data -> writes++; data.attachment }
                repeat(8) {
                    reducer.submitted()
                    repeat(MAX_ATTACHMENTS) { reducer.update(mediaUpdate(it)) }
                    reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle"}"""))
                    reducer.update(mediaUpdate(MAX_ATTACHMENTS - 1))
                }
                assertEquals(8 * MAX_ATTACHMENTS, writes)
                assertEquals(8, sink.batches.size)
                assertEquals(8, sink.events.filterIsInstance<AgentEvent.RunFinished>().size)
            }
        }

        test("excess media is dropped and later updates and runs continue") {
            with(it) {
                val sink = Recording()
                var writes = 0
                val reducer = AcpReducer(ExecutionState(SessionId("s"), sink = sink)) { data -> writes++; data.attachment }
                reducer.submitted()
                repeat(MAX_ATTACHMENTS + 2) { reducer.update(mediaUpdate(it)) }
                reducer.update(raw("""{"sessionUpdate":"agent_message_chunk","messageId":"m","content":{"type":"text","text":"Still running"}}"""))
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle"}"""))
                assertEquals(MAX_ATTACHMENTS, writes)
                val batch = sink.batches.single()
                assertEquals("Still running", batch.filterIsInstance<SessionEntry.AssistantMessage>().single().text)
                assertEquals("invalid_output_media", batch.filterIsInstance<SessionEntry.Notice>().single().code)
                assertEquals(MAX_ATTACHMENTS, batch.filterIsInstance<SessionEntry.ToolResult>().sumOf { it.attachments.size })
                reducer.submitted()
                reducer.update(mediaUpdate(99))
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle"}"""))
                assertEquals(MAX_ATTACHMENTS + 1, writes)
                assertEquals(2, sink.events.filterIsInstance<AgentEvent.RunFinished>().size)
            }
        }

        test("total media bytes are bounded and duplicate tool updates reuse storage") {
            with(it) {
                val sink = Recording()
                var writes = 0
                val reducer = AcpReducer(ExecutionState(SessionId("s"), sink = sink)) { data -> writes++; data.attachment }
                reducer.submitted()
                repeat(3) { index ->
                    val update = mediaUpdate(index, ByteArray(MAX_ATTACHMENT_TOTAL_BYTES / 2) { index.toByte() })
                    reducer.update(update)
                    reducer.update(update)
                }
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle"}"""))
                assertEquals(2, writes)
                val batch = sink.batches.single()
                assertEquals("invalid_output_media", batch.filterIsInstance<SessionEntry.Notice>().single().code)
                assertEquals(MAX_ATTACHMENT_TOTAL_BYTES, batch.filterIsInstance<SessionEntry.ToolResult>().sumOf { result -> result.attachments.sumOf { it.size } })
                assertEquals(1, sink.events.filterIsInstance<AgentEvent.RunFinished>().size)
            }
        }

        test("message media chunks retain all live and committed references") {
            with(it) {
                val sink = Recording(); val state = ExecutionState(SessionId("s"), sink = sink)
                val saved = mutableListOf<Attachment>()
                val reducer = AcpReducer(state) { data -> data.attachment.also { saved += it } }
                val images = listOf(
                    "image/png" to "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jP1sAAAAASUVORK5CYII=",
                    "image/gif" to "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7",
                )
                reducer.submitted()
                images.forEach { (mime, data) ->
                    reducer.update(raw("""{"sessionUpdate":"agent_message_chunk","messageId":"m","content":{"type":"image","mimeType":"$mime","data":"$data"}}"""))
                    assertEquals(saved, state.live().entries.filterIsInstance<SessionEntry.ToolResult>().single().attachments)
                }
                reducer.update(raw("""{"sessionUpdate":"agent_message_chunk","messageId":"m","content":{"type":"text","text":"Both images"}}"""))
                assertEquals(2, saved.size)
                assertEquals(saved, state.live().entries.filterIsInstance<SessionEntry.ToolResult>().single().attachments)
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle","stopReason":"end_turn"}"""))
                assertEquals(saved, sink.batches.single().filterIsInstance<SessionEntry.ToolResult>().single().attachments)
            }
        }

        test("tool media uses runtime storage and keeps local references") {
            with(it) {
                val sink = Recording(); val state = ExecutionState(SessionId("s"), sink = sink)
                val saved = mutableListOf<AttachmentData>()
                val reducer = AcpReducer(state) { data -> saved += data; data.attachment.copy(id = "stored") }
                reducer.submitted()
                reducer.update(raw("""{"sessionUpdate":"tool_call_update","toolCallId":"t","title":"Image","status":"completed","content":[{"type":"content","content":{"type":"image","mimeType":"image/png","data":"iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jP1sAAAAASUVORK5CYII="}}]}"""))
                reducer.update(raw("""{"sessionUpdate":"state_update","state":"idle","stopReason":"end_turn"}"""))
                assertEquals(1, saved.size)
                assertEquals("stored", sink.batches.single().filterIsInstance<SessionEntry.ToolResult>().single().attachments.single().id)
            }
        }
    }
}
