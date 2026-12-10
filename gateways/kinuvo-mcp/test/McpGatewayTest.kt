package kinuvo.gateways.mcp

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import arrow.core.raise.context.either
import kinuvo.harness.*
import kinuvo.protocol.Api
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.*
import kinuvo.protocol.session.*
import kinuvo.protocol.execution.*
import kinuvo.server.tools.ToolScope
import kinuvo.testing.server.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

val McpGatewayTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("rejection is unsafe when a tool starts before the lease drains") {
        val external = FakeHarness()
        val agent = AgentId("external")
        TestServer.start(harnesses = listOf(external), scenario = { externalAgent(external, agent.value) }).use { server ->
            val id = server.startSession(agent).id
            val access = McpAccess()
            val state = ExecutionState(id, sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) {}
                override suspend fun commit(entries: List<SessionEntry>) {}
            })
            val delegate = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) =
                    object : ExecutionSession {
                        override val acceptsMcp = true
                        override val capabilities = ExecutionCapabilities()
                        override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                            val lease = either { access.resolve(requireNotNull(input.mcp).authorization) }.getOrNull()!!
                            val run = requireNotNull(lease.run)
                            CoroutineScope(run.job).launch(start = CoroutineStart.UNDISPATCHED) {
                                try { awaitCancellation() }
                                finally {
                                    withContext(NonCancellable) {
                                        state.boundSink().publish(AgentEvent.ToolCallStart(ToolCallId("late"), "read", "{}"))
                                    }
                                }
                            }
                            assertFalse(state.hasStartedTool())
                            throw ExecutionRejected("Prompt rejected")
                        }
                        override suspend fun cancel() {}
                        override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                    }
            }
            val factory = McpExecutionFactory(delegate, server.harness, access) { "http://127.0.0.1" }
            val registration = AgentRegistration(agent, "External", "acp")
            val session = factory.open(HarnessConnection("acp", "ACP", ExecutionConnection.Acp(listOf("mock"))), registration, state, ExecutionBroker(state), this)
            try {
                val failure = assertFailsWith<IllegalStateException> { session.prompt(ExecutionInput("wake")) }
                assertIs<ExecutionRejected>(failure.cause)
                assertTrue(state.hasStartedTool())
            } finally { session.close() }
        }
    }

    test("submit takes the lease like prompt") {
        val external = FakeHarness()
        val agent = AgentId("external")
        TestServer.start(harnesses = listOf(external), scenario = { externalAgent(external, agent.value) }).use { server ->
            val id = server.startSession(agent).id
            val access = McpAccess()
            val state = ExecutionState(id, sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) {}
                override suspend fun commit(entries: List<SessionEntry>) {}
            })
            val delegate = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) =
                    object : ExecutionSession {
                        override val acceptsMcp = true
                        override val capabilities = ExecutionCapabilities()
                        override suspend fun prompt(input: ExecutionInput) = error("submit must not fall back to prompt")
                        override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance {
                            assertNotNull(either { access.resolve(requireNotNull(input.mcp).authorization) }.getOrNull()?.run)
                            return ExecutionAcceptance("leased")
                        }
                        override suspend fun cancel() {}
                        override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                    }
            }
            val factory = McpExecutionFactory(delegate, server.harness, access) { "http://127.0.0.1" }
            val session = factory.open(HarnessConnection("acp", "ACP", ExecutionConnection.Acp(listOf("mock"))), AgentRegistration(agent, "External", "acp"), state, ExecutionBroker(state), this)
            try { assertEquals(ExecutionAcceptance("leased"), session.submit(ExecutionInput("wake"), SteeringSource.None)) }
            finally { session.close() }
        }
    }

    test("a late Lost doesn't close a newer execution's lease") {
        val external = FakeHarness()
        val agent = AgentId("external")
        TestServer.start(harnesses = listOf(external), scenario = { externalAgent(external, agent.value) }).use { server ->
            val id = server.startSession(agent).id
            val access = McpAccess()
            val delegate = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) =
                    object : ExecutionSession {
                        override val acceptsMcp = true
                        override val capabilities = ExecutionCapabilities()
                        override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                            assertNotNull(either { access.resolve(requireNotNull(input.mcp).authorization) }.getOrNull()?.run)
                            return ExecutionAcceptance()
                        }
                        override suspend fun cancel() {}
                        override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                    }
            }
            val factory = McpExecutionFactory(delegate, server.harness, access) { "http://127.0.0.1" }
            val config = HarnessConnection("acp", "ACP", ExecutionConnection.Acp(listOf("mock")))
            val registration = AgentRegistration(agent, "External", "acp")
            fun state() = ExecutionState(id, sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) {}
                override suspend fun commit(entries: List<SessionEntry>) {}
            })
            val old = state().let { factory.open(config, registration, it, ExecutionBroker(it), this) }
            val replacement = state().let { factory.open(config, registration, it, ExecutionBroker(it), this) }
            try {
                server.harness.log.publish(agent, id, AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Lost))
                replacement.prompt(ExecutionInput("still leased"))
            } finally { old.close(); replacement.close() }
        }
    }

    test("local management tools are exposed but external identity is excluded") {
        lateinit var agent: Agent
        val external = FakeHarness("external", "External host")
        val caller = Agent(AgentId("external"), "External", AgentConfig())
        TestServer.start(harnesses = listOf(external), scenario = {
            agent = agent("work")
            externalAgent(external, caller.id.value)
        }).use { server ->
            suspend fun names(who: Agent): Set<String> {
                val session = server.startSession(who.id)
                val composed = server.harness.composer.compose(who, session.id, scope = ToolScope.only("agent_manage"))
                val access = McpAccess()
                val run = McpAccess.Run(composed.tools, composed.gate, ToolTurn(emit = {}), SupervisorJob())
                val credential = McpAccess.Session().also { it.run = run }
                val token = access.issue(credential)
                try {
                    val response = McpEndpoint(access).handle("Bearer $token", """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
                    return Json.parseToJsonElement(response.body!!).jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray
                        .map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet()
                } finally { access.revoke(credential); run.job.cancel() }
            }
            assertEquals(setOf("agent_get", "agent_update", "agent_create", "mcp_list", "mcp_add", "mcp_remove", "mcp_test", "mcp_login", "session_configure"), names(agent))
            assertTrue(names(caller).isEmpty())
        }
    }

    test("external caller can spawn and wait through server tools") {
        lateinit var agent: Agent
        val external = FakeHarness("external", "External host")
        val caller = Agent(AgentId("external"), "External", AgentConfig(approvals = "full"))
        TestServer.start(harnesses = listOf(external), script = { reply("child answer") }, scenario = {
            agent = agent("work") { it.copy(approvals = "full") }
            externalAgent(external, caller.id.value)
        }).use { server ->
            val session = server.startSession(caller.id)
            val composed = server.harness.composer.compose(caller, session.id, scope = ToolScope.only("agents_spawn", "agents_wait"))
            val access = McpAccess()
            val endpoint = McpEndpoint(access)
            val run = McpAccess.Run(composed.tools, composed.gate, ToolTurn(emit = { server.harness.log.publish(caller.id, session.id, it) }), SupervisorJob())
            val credential = McpAccess.Session().also { it.run = run }
            val token = access.issue(credential)
            suspend fun call(name: String, args: JsonObject): String {
                val response = endpoint.handle("Bearer $token", buildJsonObject {
                    put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                    putJsonObject("params") { put("name", name); put("arguments", args) }
                }.toString())
                assertEquals(200, response.status)
                return Json.parseToJsonElement(response.body!!).jsonObject.getValue("result").jsonObject.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
            }
            val spawned = Json.parseToJsonElement(call("agents_spawn", buildJsonObject { put("goal", "work"); put("agent_id", agent.id.value) })).jsonObject
            val id = spawned.getValue("sessionId").jsonPrimitive.content
            val waiting = call("agents_wait", buildJsonObject { put("session_ids", JsonArray(listOf(JsonPrimitive(id)))); put("timeout_seconds", "5") })
            assertTrue(server.harness.log.pending(session.id).isEmpty())
            val result = Json.parseToJsonElement(waiting).jsonObject.getValue("children").jsonArray.single().jsonObject
            assertEquals(id, result.getValue("sessionId").jsonPrimitive.content)
            assertEquals("child answer", result.getValue("result").jsonPrimitive.content)
            access.revoke(credential); run.job.cancel()
        }
    }

    test("scope policy approval audit and revocation use the real server") {
        lateinit var agent: Agent
        val output = "deployed" + "😀".repeat(5000) + "TAIL"
        val server = TestServer.start(plugins = listOf(FakeTools(
            FakeTool("deploy", Risk.High) { output }, FakeTool("other") { "other" },
        )), scenario = { agent = agent("work"); withoutDefaultAgent() })
        server.use {
            val session = server.startSession(agent.id)
            val composed = server.harness.composer.compose(agent, session.id, scope = ToolScope.only("deploy"))
            val access = McpAccess()
            val endpoint = McpEndpoint(access)
            val run = McpAccess.Run(composed.tools, composed.gate, ToolTurn(emit = { event ->
                server.harness.log.publish(agent.id, session.id, event)
            }), SupervisorJob(), maxResultTokens = 100)
            val credential = McpAccess.Session().also { it.run = run }
            val token = access.issue(credential)
            fun request(method: String, params: JsonObject = JsonObject(emptyMap())) = buildJsonObject {
                put("jsonrpc", "2.0"); put("id", 1); put("method", method); put("params", params)
            }.toString()
            val listed = endpoint.handle("Bearer $token", request("tools/list"))
            val names = Json.parseToJsonElement(listed.body!!).jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
            assertTrue("deploy" in names)
            assertFalse("other" in names)
            val call = async { endpoint.handle("Bearer $token", request("tools/call", buildJsonObject { put("name", "deploy") })) }
            val approval = withTimeout(5000) {
                while (true) {
                    server.harness.log.pending(session.id).filterIsInstance<PendingInteraction.Approval>().firstOrNull()?.let { return@withTimeout it }
                    yield()
                }
                error("unreachable")
            }
            assertTrue(server.harness.approvals.respond(approval.id, ApprovalDecision.AllowOnce))
            val response = call.await().body!!
            assertTrue(response.contains("deployed"))
            assertTrue(response.contains("TAIL"))
            assertTrue(response.contains("chars omitted"))
            assertTrue(response.length < 2000)
            assertTrue(server.harness.log.pending(session.id).isEmpty())
            access.revoke(credential); run.job.cancel()
            assertEquals(McpError.InvalidCredential, either { access.resolve("Bearer $token") }.leftOrNull())
            assertEquals(401, endpoint.handle("Bearer $token", request("tools/list")).status)
        }
    }
}
