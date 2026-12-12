package kinuvo.server

import kinuvo.protocol.agent.AgentOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.client.KinuvoException
import kinuvo.protocol.Api
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.WireErrorReason
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.*
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.team.*
import kinuvo.testing.server.TestServer
import kinuvo.testing.server.FakeHarness
import kotlinx.coroutines.*
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.*

private class TeamsTestFixture {
    val a = AgentId("first")
    val b = AgentId("second")
    suspend fun await(server: TestServer, id: TeamId, predicate: (TeamSnapshot) -> Boolean): TeamSnapshot = withTimeout(10000) {
        while (true) {
            val snapshot = throwing<TeamError, _> { server.harness.teams!!.get(id) }
            if (predicate(snapshot)) return@withTimeout snapshot
            yield()
        }
        error("unreachable")
    }
    suspend fun idle(server: TestServer, id: TeamId, replies: Int) = await(server, id) { it.runningMember == null && it.team.log.count { it.kind == TeamEntryKind.Reply } >= replies }
}

val TeamsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { TeamsTestFixture() } asContextForEach {
        test("routing context and durability") {
            with(it) {
                val home = Files.createTempDirectory("teams").toFile()
                lateinit var saved: Team
                try {
                    TestServer.start(home = Path(home.path), script = { reply("member reply") }, scenario = {
                        agent("first") { it.copy(approvals = "full") }; agent("second") { it.copy(approvals = "full") }
                    }).use { server ->
                        val client = server.client(token = server.auth.sessionToken()); client.connect()
                        val team = client.call(TeamOperations.Create, TeamSpec("Work", listOf(a, b))).team
                        client.call(TeamOperations.Send, TeamSendParams(team.id, "hello"))
                        assertEquals(a, idle(server, team.id, 1).team.log.last().agentId)
                        client.call(TeamOperations.Send, TeamSendParams(team.id, "@second next"))
                        assertEquals(b, idle(server, team.id, 2).team.log.last().agentId)
                        assertContains(server.prompts.inputs.last().text, "hello")
                        assertContains(server.prompts.inputs.last().text, "member reply")
                        client.call(TeamOperations.Send, TeamSendParams(team.id, "@first @second together"))
                        saved = idle(server, team.id, 4).team
                        assertEquals(listOf(a, b), saved.log.filter { it.kind == TeamEntryKind.Reply }.takeLast(2).map { it.agentId })
                        assertTrue(saved.members.all { it.cursor > 0 })
                        assertTrue(server.harness.log.page(a, null, 100).sessions.none { s -> team.members.any { it.sessionId == s.id } })
                    }
                    TestServer.start(home = Path(home.path)).use { server -> assertEquals(saved, throwing<TeamError, _> { server.harness.teams!!.get(saved.id).team }) }
                } finally { home.deleteRecursively() }
            }
        }

        test("handoff is bounded and does not share tools") {
            with(it) {
                TestServer.start(script = {
                    on("[Handoff second -> first]") { toolCall("team_handoff", """{"agent_id":"second","note":"go"}"""); reply("A again") }
                    on("[Handoff first -> second]") { toolCall("team_handoff", """{"agent_id":"first","note":"back"}"""); reply("B answer") }
                    on("start") { toolCall("team_handoff", """{"agent_id":"second","note":"go"}"""); reply("A answer") }
                }, scenario = {
                    agent("first") { it.copy(approvals = "full") }; agent("second") { it.copy(approvals = "full") }
                }).use { server ->
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    val team = client.call(TeamOperations.Create, TeamSpec("Work", listOf(a, b))).team
                    client.call(TeamOperations.Send, TeamSendParams(team.id, "start"))
                    val result = idle(server, team.id, 5)
                    assertEquals(4, result.team.log.count { it.kind == TeamEntryKind.Handoff })
                    assertContains(server.prompts.inputs[1].text, "go")
                    assertContains(server.prompts.inputs[1].text, "A answer")
                    assertFalse(server.prompts.inputs[1].text.contains("team_handoff"))
                }
            }
        }

        test("approval attribution answer and cancel") {
            with(it) {
                TestServer.start(script = {
                    on("hold") { toolCall("team_handoff", """{"agent_id":"second","note":"continue"}"""); reply("done") }
                }, scenario = {
                    agent("first") { it.copy(approvals = "strict") }; agent("second")
                }).use { server ->
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    val team = client.call(TeamOperations.Create, TeamSpec("Work", listOf(a, b))).team
                    client.call(TeamOperations.Send, TeamSendParams(team.id, "hold"))
                    val pending = await(server, team.id) { it.pending.isNotEmpty() }.pending.single()
                    assertEquals(a, pending.agentId)
                    assertIs<PendingInteraction.Approval>(pending.interaction)
                    server.client("owner").connect()
                    val phone = server.client("phone").also { it.connect() }
                    assertFailsWith<Exception> { phone.call(TeamOperations.Respond, TeamRespondParams(team.id, pending.interaction.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))) }
                    assertTrue(client.call(TeamOperations.Respond, TeamRespondParams(team.id, pending.interaction.id, InteractionAnswer.Approval(ApprovalDecision.Deny()))))
                    idle(server, team.id, 1)
                    val entries = server.harness.store.entries(a, pending.sessionId)
                    val decision = entries.filterIsInstance<SessionEntry.InteractionResolved>().single()
                    val approval = pending.interaction as PendingInteraction.Approval
                    assertEquals(listOf("deny", approval.toolCallId.value), listOf(decision.decision, decision.toolCallId))
                    assertNotNull(decision.answeredBy)
                    assertTrue(entries.indexOf(decision) < entries.indexOfFirst { it is SessionEntry.ToolResult && it.id == approval.toolCallId })
                    client.call(TeamOperations.Send, TeamSendParams(team.id, "hold again"))
                    await(server, team.id) { it.pending.isNotEmpty() }
                    client.call(TeamOperations.Stop, team.id)
                    val stopped = await(server, team.id) { it.runningMember == null }
                    assertTrue(stopped.pending.isEmpty())
                }
            }
        }

        test("declared errors reach the client with their code and message") {
            with(it) {
                TestServer.start(script = {
                    on("hold") { toolCall("team_handoff", """{"agent_id":"second","note":"continue"}"""); reply("done") }
                }, scenario = {
                    agent("first") { it.copy(approvals = "strict") }; agent("second")
                }).use { server ->
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    suspend fun fails(block: suspend () -> Unit) = assertFailsWith<KinuvoException> { block() }.let { e -> Triple(e.code, e.message, e) }
                    assertEquals(Pair("not_found", "No Team 'nope'"), fails { client.call(TeamOperations.Get, TeamId("nope")) }.let { it.first to it.second })
                    assertEquals(Pair("not_found", "No Team 'nope'"), fails { client.call(TeamOperations.Stop, TeamId("nope")) }.let { it.first to it.second })
                    assertEquals(Pair("invalid_params", "A Team name has 1 to 120 characters"), fails { client.call(TeamOperations.Create, TeamSpec(" ", listOf(a))) }.let { it.first to it.second })
                    assertEquals(Pair("invalid_params", "A Team has 1 to 16 different members"), fails { client.call(TeamOperations.Create, TeamSpec("Work", emptyList())) }.let { it.first to it.second })
                    assertEquals(Pair("invalid_params", "The default member must be a member"), fails { client.call(TeamOperations.Create, TeamSpec("Work", listOf(a), b)) }.let { it.first to it.second })
                    assertEquals(Pair("invalid_params", "Unknown Agent 'ghost'"), fails { client.call(TeamOperations.Create, TeamSpec("Work", listOf(AgentId("ghost")))) }.let { it.first to it.second })
                    val team = client.call(TeamOperations.Create, TeamSpec("Work", listOf(a, b))).team
                    assertEquals(Pair("invalid_params", "Write a message"), fails { client.call(TeamOperations.Send, TeamSendParams(team.id, " ")) }.let { it.first to it.second })
                    client.call(TeamOperations.Send, TeamSendParams(team.id, "hold"))
                    val pending = await(server, team.id) { it.pending.isNotEmpty() }.pending.single()
                    val busy = Pair("conflict", "The Team is running")
                    assertEquals(busy, fails { client.call(TeamOperations.Send, TeamSendParams(team.id, "again")) }.let { it.first to it.second })
                    assertEquals(busy, fails { client.call(TeamOperations.Update, UpdateTeamParams(team.id, TeamSpec("Renamed", listOf(a, b)))) }.let { it.first to it.second })
                    assertEquals(busy, fails { client.call(TeamOperations.Delete, team.id) }.let { it.first to it.second })
                    server.client("owner").connect()
                    val phone = server.client("phone").also { it.connect() }
                    val refused = fails { phone.call(TeamOperations.Respond, TeamRespondParams(team.id, pending.interaction.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))) }.third
                    assertIs<KinuvoException.Forbidden>(refused)
                    assertTrue(refused.management)
                    assertEquals(MANAGEMENT_REQUIRED, TeamError.ManagementRequired.message)
                    assertEquals(WireErrorReason.Management, refused.data?.let { (it as JsonObject)["reason"]?.jsonPrimitive?.content })
                    assertTrue(client.call(TeamOperations.Respond, TeamRespondParams(team.id, pending.interaction.id, InteractionAnswer.Approval(ApprovalDecision.Deny()))))
                    assertFalse(client.call(TeamOperations.Respond, TeamRespondParams(team.id, pending.interaction.id, InteractionAnswer.Approval(ApprovalDecision.Deny()))))
                    idle(server, team.id, 1)
                }
            }
        }

        test("an Agent deleted while members are made is not found") {
            with(it) {
                val external = FakeHarness()
                val gate = CompletableDeferred<Unit>()
                external.openGates.add(gate)
                TestServer.start(harnesses = listOf(external), scenario = {
                    agent("first"); externalAgent(external, "second", "External")
                }).use { server ->
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    val creating = async { runCatching { client.call(TeamOperations.Create, TeamSpec("Work", listOf(b, a))) } }
                    while (external.opened.isEmpty()) yield()
                    client.call(AgentOperations.Delete, AgentRef(a))
                    gate.complete(Unit)
                    val error = assertIs<KinuvoException.NotFound>(creating.await().exceptionOrNull())
                    assertEquals("No agent 'first'", error.message)
                    assertTrue(client.call(TeamOperations.List, Unit).isEmpty())
                }
            }
        }

        test("external members and crud use the host harness registry") {
            with(it) {
                val external = FakeHarness()
                TestServer.start(harnesses = listOf(external), scenario = {
                    agent("first"); externalAgent(external, "second", "External")
                }).use { server ->
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    val team = client.call(TeamOperations.Create, TeamSpec("Work", listOf(a, b))).team
                    client.call(TeamOperations.Update, UpdateTeamParams(team.id, TeamSpec("Renamed", listOf(a, b), b)))
                    client.call(TeamOperations.Send, TeamSendParams(team.id, "hello external"))
                    val result = idle(server, team.id, 1)
                    assertEquals(b, result.team.log.last().agentId)
                    assertEquals("Fake harness replied", result.team.log.last().text)
                    client.call(TeamOperations.Delete, team.id)
                    assertTrue(client.call(TeamOperations.List, Unit).isEmpty())
                }
            }
        }

        test("activation budget is shared and exhaustion stops the team") {
            with(it) {
                TestServer.start(script = {
                    on("second wait") { toolCall("ask_user", """{"questions":[{"id":"ok","label":"Wait","kind":"text"}]}""") }
                    on("hold") {
                        toolCall("ask_user", """{"questions":[{"id":"ok","label":"Wait","kind":"text"}]}""")
                        toolCall("team_handoff", """{"agent_id":"second","note":"second wait"}""")
                        reply("first done")
                    }
                }, scenario = {
                    agent("first") { it.copy(approvals = "full") }; agent("second") { it.copy(approvals = "full") }
                }).use { server ->
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    val team = client.call(TeamOperations.Create, TeamSpec("Work", listOf(a, b))).team
                    client.call(TeamOperations.Send, TeamSendParams(team.id, "hold"))
                    val first = await(server, team.id) { it.pending.isNotEmpty() }.pending.single()
                    repeat(60) { server.harness.subAgents!!.consume(team.members.first().sessionId) }
                    client.call(TeamOperations.Respond, TeamRespondParams(team.id, first.interaction.id, InteractionAnswer.Questions(mapOf("ok" to listOf("yes")))))
                    await(server, team.id) { it.pending.any { p -> p.agentId == b } }
                    try { repeat(5) { server.harness.subAgents!!.consume(team.members.last().sessionId) }; fail("Budget must stop the Team") }
                    catch (_: CancellationException) { }
                    await(server, team.id) { it.runningMember == null }
                    Unit
                }
            }
        }
    }
}
