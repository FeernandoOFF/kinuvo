package kinuvo.server

import arrow.core.raise.either
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.AgentConfig
import kinuvo.harness.FinishReason
import kinuvo.harness.ModelClient
import kinuvo.harness.ModelError
import kinuvo.harness.ModelEvent
import kinuvo.harness.ModelPurpose
import kinuvo.harness.ModelRequest
import kinuvo.harness.ModelUsage
import kinuvo.harness.ModelUse
import kinuvo.harness.builtin.AgentModel
import kinuvo.protocol.capability.CapabilityState
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.model.ProviderModelRef
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionSettings
import kinuvo.protocol.usage.RequestKind
import kinuvo.protocol.usage.RequestMetrics
import kinuvo.protocol.workflow.StepId
import kinuvo.protocol.workflow.StepStatus
import kinuvo.protocol.workflow.Workflow
import kinuvo.protocol.workflow.WorkflowEdge
import kinuvo.protocol.workflow.WorkflowId
import kinuvo.protocol.workflow.WorkflowRun
import kinuvo.protocol.workflow.WorkflowRunStatus
import kinuvo.protocol.workflow.WorkflowStep
import kinuvo.server.store.ReflectionConfig
import kinuvo.testing.testSources
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Each model answers with its own ID, unless it is [failing]; [unavailable] models report themselves offline. */
private class ScriptedModels(private val unavailable: Set<String> = emptySet(), private val failing: Set<String> = emptySet(), private val finish: FinishReason = FinishReason.Stop) : TestModelProvider {
    val requests = mutableListOf<ModelRequest>()
    var clients = 0
    override val id = "test"
    override suspend fun models() = listOf(ModelInfo("tools"), ModelInfo("small"), ModelInfo("custom"))
    override suspend fun availability(model: String) = if (model in unavailable) CapabilityState.unavailable("offline") else CapabilityState()
    override fun model(config: AgentConfig): AgentModel = error("Requests go through the client")
    override fun client(config: AgentConfig, info: ModelInfo?) = also { clients++ }.let { object : ModelClient {
        override suspend fun models() = emptyList<ModelInfo>()
        override fun stream(request: ModelRequest): Flow<ModelEvent> {
            requests += request
            return if (request.model in failing) flowOf(ModelEvent.Failed(ModelError.Auth("Signed out")))
            else flowOf(ModelEvent.TextDelta(request.model), ModelEvent.Finished(finish, ModelUsage(7, 1)))
        }
    } }
}

val KernelModelsTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("truncated Workflow and Reflection requests raise Incomplete and record failed usage") {
        val fixture = RuntimeFixture(providers = listOf(ScriptedModels(finish = FinishReason.Length)), sources = testScope.testSources())
        val harness = fixture.runtime()
        try {
            val usage = mutableListOf<RequestMetrics>()
            val models = KernelModels(harness, harness.composer, unmanagedModels = false) { _, metrics -> usage += metrics }
            for (purpose in listOf(ModelPurpose.WorkflowStep, ModelPurpose.Reflection)) {
                assertIs<ModelError.Incomplete>(either {
                    models.complete(ModelUse(purpose, fixture.agent.id), "", listOf(SessionEntry.UserMessage("hi")))
                }.leftOrNull())
            }
            assertEquals(listOf(RequestKind.Chat, RequestKind.Reflection), usage.map { it.kind })
            assertTrue(usage.all { !it.success && it.inputTokens == 7 && it.outputTokens == 1 })
        } finally { harness.close() }
    }

    test("a truncated model step fails the Workflow and skips dependent steps") {
        val provider = ScriptedModels(finish = FinishReason.Length)
        val fixture = RuntimeFixture(providers = listOf(provider), sources = testScope.testSources())
        val harness = fixture.runtime()
        try {
            val scope = testScope.backgroundScope
            val runs = Runs(harness.log, scope, harness.native, harness.sources.ids)
            val finished = CompletableDeferred<WorkflowRun>()
            val workflows = Workflows(harness, runs, scope, runChanged = { if (it.status != WorkflowRunStatus.Running) finished.complete(it) }, stopSession = {})
            val model = StepId("model")
            val dependent = StepId("dependent")
            val workflow = Workflow(WorkflowId("truncated"), "Truncated", listOf(
                WorkflowStep.Model(model, "hi"), WorkflowStep.Model(dependent, "Use {{steps.model.output}}"),
            ), listOf(WorkflowEdge(model, dependent)), agentId = fixture.agent.id)
            assertTrue(either { workflows.save(workflow, create = true); workflows.run(workflow.id) }.isRight())
            val failed = finished.await()
            assertEquals(WorkflowRunStatus.Failed, failed.status)
            assertEquals(StepStatus.Failed, failed.steps.getValue(model).status)
            assertTrue(failed.steps.getValue(model).error.orEmpty().contains("truncated"))
            assertNull(failed.steps.getValue(model).output)
            assertEquals(StepStatus.Skipped, failed.steps.getValue(dependent).status)
            assertEquals(1, provider.requests.size)
        } finally { harness.close() }
    }

    test("a Workflow step's override answers, else the Agent's own model, and usage names the use") {
        val provider = ScriptedModels()
        val fixture = RuntimeFixture(providers = listOf(provider))
        val harness = fixture.runtime()
        try {
            val usage = mutableListOf<Pair<ModelUse, RequestMetrics>>()
            val models = KernelModels(harness, harness.composer, unmanagedModels = false) { use, metrics -> usage += use to metrics }
            val history = listOf(SessionEntry.Context("Be brief"), SessionEntry.UserMessage("hi"))
            val override = ModelUse(ModelPurpose.WorkflowStep, fixture.agent.id, model = ProviderModelRef("test", "custom"))
            assertEquals("custom", either { models.complete(override, "", history) }.getOrNull())
            assertEquals("tools", either { models.complete(ModelUse(ModelPurpose.WorkflowStep, fixture.agent.id), "", history) }.getOrNull())
            assertEquals(history, provider.requests.first().history)
            assertEquals("", provider.requests.first().instructions)
            assertEquals(listOf("custom", "tools"), usage.map { it.second.model })
            assertEquals(override, usage.first().first)
            assertTrue(usage.all { (_, metrics) -> metrics.success && metrics.kind == RequestKind.Chat && metrics.inputTokens == 7 })
        } finally { harness.close() }
    }

    test("Reflection uses the utility model, but a Hidden Session's only its pinned one") {
        val provider = ScriptedModels()
        val fixture = RuntimeFixture(providers = listOf(provider))
        val harness = fixture.runtime()
        try {
            fixture.reflectionConfig = ReflectionConfig("test", "small")
            val open = harness.store.createSession(fixture.agent.id, "")
            assertEquals("small", harness.models.choose(ModelUse(ModelPurpose.Reflection, fixture.agent.id, open.id)).agent.config.model)
            val hidden = harness.store.createSession(fixture.agent.id, "")
            harness.store.append(fixture.agent.id, hidden.id, SessionEntry.Settings(SessionSettings(model = "custom", provider = "test")))
            harness.store.append(fixture.agent.id, hidden.id, SessionEntry.Details(hidden = true))
            assertEquals("custom", harness.models.choose(ModelUse(ModelPurpose.Reflection, fixture.agent.id, hidden.id)).agent.config.model)
            assertFailsWith<IllegalStateException> {
                harness.models.choose(ModelUse(ModelPurpose.Title, fixture.agent.id, hidden.id, ProviderModelRef("test", "small")))
            }
        } finally { harness.close() }
    }

    test("a Session that can't be read fails closed: no client is built and nothing streams") {
        val provider = ScriptedModels()
        val fixture = RuntimeFixture(providers = listOf(provider))
        val harness = fixture.runtime()
        try {
            fixture.reflectionConfig = ReflectionConfig("test", "small")
            val unreadable = harness.store.createSession(fixture.agent.id, "").id
            fixture.unreadable = setOf(unreadable)
            assertFailsWith<Exception> { harness.models.choose(ModelUse(ModelPurpose.Reflection, fixture.agent.id, unreadable)) }
            assertTrue(either { assertFailsWith<Exception> {
                harness.models.complete(ModelUse(ModelPurpose.Title, fixture.agent.id, unreadable), "", listOf(SessionEntry.UserMessage("secret")))
            } }.isRight())
            assertEquals(0, provider.clients)
            assertTrue(provider.requests.isEmpty())
        } finally { harness.close() }
    }

    test("an unavailable override fails before any request; a failed request raises its error") {
        val provider = ScriptedModels(unavailable = setOf("custom"), failing = setOf("tools"))
        val fixture = RuntimeFixture(providers = listOf(provider))
        val harness = fixture.runtime()
        try {
            val usage = mutableListOf<RequestMetrics>()
            val models = KernelModels(harness, harness.composer, unmanagedModels = false) { _, metrics -> usage += metrics }
            val history = listOf(SessionEntry.UserMessage("hi"))
            assertEquals("offline", assertFailsWith<IllegalStateException> {
                either { models.complete(ModelUse(ModelPurpose.WorkflowStep, fixture.agent.id, model = ProviderModelRef("test", "custom")), "", history) }
            }.message)
            assertTrue(provider.requests.isEmpty())
            assertEquals(ModelError.Auth("Signed out"), either { models.complete(ModelUse(ModelPurpose.WorkflowStep, fixture.agent.id), "", history) }.leftOrNull())
            assertEquals(listOf(false), usage.map { it.success })
        } finally { harness.close() }
    }
}
