package kinuvo.ui.e2e

import kinuvo.protocol.agent.AgentOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.Api

val OnboardingFlowTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("empty agents show an error and allow retry") {
        appTest("onboarding-empty", desktop = true, onboarding = true,
            scenario = { agent -> withoutAgent(agent) }) {
            val error = "This Server returned no Agents. Check its Agents folder and access permissions, then try again."
            tap("Set up on this device")
            await(error)
            tap("Set up on this device")
            await(error)
            gone("Starting…")
            requestsAtLeast(AgentOperations.List, 2)
            assertScreenshot("retry")
        }
    }

    test("existing agent advances to model setup") {
        appTest("onboarding-agent", desktop = true, onboarding = true) {
            await("Set up on this device")
            tap("Set up on this device")
            await(Regex.escape("Which mind should I use?"))
            assertScreenshot("model")
        }
    }

    test("existing agent advances to model setup in dark mode") {
        appTest("onboarding-agent-dark", desktop = true, onboarding = true, dark = true) {
            await("Set up on this device")
            tap("Set up on this device")
            await(Regex.escape("Which mind should I use?"))
            assertScreenshot("model")
        }
    }
}
