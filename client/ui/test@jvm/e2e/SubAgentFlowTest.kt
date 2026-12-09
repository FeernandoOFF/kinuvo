package kinuvo.ui.e2e

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.capability.ExecutionLocation
import kinuvo.protocol.model.ModelInfo
import kinuvo.testing.server.FakeModelProvider
import kinuvo.testing.server.FakeModels

val SubAgentFlowTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("private cloud target fails as plain tool call") {
        appTest("sub-agent-cloud", plugins = listOf(
            FakeModels(FakeModelProvider("cloud", "Cloud", listOf(ModelInfo("cloud", location = ExecutionLocation.External)))),
        ), scenario = {
            agent("nova", "Nova") { config -> config.copy(provider = "cloud", model = "cloud") }
        }, script = {
            on("Hello from Maestro") {
                toolCall("agents_spawn", """{"agent_id":"nova","private":true,"goal":"Summarize the fixture notes"}""")
                reply("Spawn attempt finished")
            }
        }) {
            sendFirstMessage()
            scrollTo("Allow agents_spawn\\?")
            tap("Allow once")
            await("Spawn attempt finished")
            scrollTo("agents_spawn")
            await("Failed")
            gone("Starting…")
            gone("Sub-agent: Nova")
            tap("agents_spawn")
            await(".*Nova has no on-device model.*")
            screenshot("failed")
        }
    }

    test("spawned sub agent opens its session and links back") {
        appTest("sub-agent", script = {
            on("Hello from Maestro") { toolCall("agents_spawn", """{"goal":"Summarize the fixture notes"}"""); reply("Sub-agent started") }
            on("Summarize the fixture notes") { reply("Fixture summary") }
        }) {
            sendFirstMessage()
            scrollTo("Allow agents_spawn\\?")
            tap("Allow once")
            await("Sub-agent started")
            scrollTo("Sub-agent: E2E Agent")
            await("Done")
            screenshot("spawned")
            tap("Summarize the fixture notes")
            await("Sub-agent of E2E Agent")
            await("Fixture summary")
            screenshot("child")
            tap("Open parent")
            await("Sub-agent started")
        }
    }

    test("finished sub agent wakes the parent") {
        appTest("sub-agent-wake", script = {
            on("Hello from Maestro") { toolCall("agents_spawn", """{"goal":"Summarize the fixture notes"}"""); reply("Sub-agent started") }
            on("Summarize the fixture notes") { reply("Fixture summary") }
        }) {
            sendFirstMessage()
            scrollTo("Allow agents_spawn\\?")
            tap("Allow once")
            await("Sub-agent started")
            scrollTo("E2E Agent finished")
            screenshot("woken")
            tap("Result")
            await("Fixture summary")
            screenshot("woken-result")
        }
    }
}
