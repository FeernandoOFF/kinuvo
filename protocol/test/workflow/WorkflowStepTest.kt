package kinuvo.protocol.workflow

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.model.ProviderModelRef
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertNull

val WorkflowStepTest by testSuite {
    test("condition inputs and branches round trip") {
        val w = Workflow(WorkflowId("w"), "W", listOf(
            WorkflowStep.Condition(StepId("c"), "{{input.n}}", ConditionOp.GreaterThan, "2"),
            WorkflowStep.Tool(StepId("t"), "echo")),
            listOf(WorkflowEdge(StepId("c"), StepId("t"), true)),
            description = "Compare", inputs = listOf(WorkflowInput("n", "A number", "3")))
        assertEquals(w, ProtocolJson.decodeFromString<Workflow>(ProtocolJson.encodeToString(w)))
        val run = WorkflowRun(WorkflowRunId("r"), w.id, WorkflowRunStatus.Done, 1,
            steps = emptyMap(), workflow = w, input = buildJsonObject { put("n", 4) }, output = "ok", retryOf = WorkflowRunId("old"))
        assertEquals(run, ProtocolJson.decodeFromString<WorkflowRun>(ProtocolJson.encodeToString(run)))
    }

    test("tool and model steps round trip") {
        val workflow = Workflow(WorkflowId("w"), "W", listOf(
            WorkflowStep.Tool(StepId("t"), "echo", buildJsonObject { put("a", "{{steps.x.output.a}}") }, Position(1f, 2f)),
            WorkflowStep.Model(StepId("m"), "summarise", "be brief", ProviderModelRef("p", "m1")),
            WorkflowStep.Review(StepId("r"), "Check the draft", "{{steps.m.output}}", Position(3f, 4f)),
        ), agentId = AgentId("work"))
        val text = ProtocolJson.encodeToString(workflow)
        assertEquals(workflow, ProtocolJson.decodeFromString<Workflow>(text))
    }

    test("review step uses its own type and defaults to no value") {
        val step = ProtocolJson.decodeFromString<WorkflowStep>("""{"type":"review","id":"r","text":"Ok?"}""")
        assertEquals(WorkflowStep.Review(StepId("r"), "Ok?"), step)
    }

    test("stored workflows without runs as agent stay valid") {
        val old = """{"id":"w","name":"W","steps":[{"type":"approval","id":"a","text":"ok"}]}"""
        assertNull(ProtocolJson.decodeFromString<Workflow>(old).agentId)
    }
}
