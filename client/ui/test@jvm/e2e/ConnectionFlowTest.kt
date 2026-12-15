package kinuvo.ui.e2e

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

private const val PairAgain = "Server address changed"

val ConnectionFlowTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("asks to pair again when the only saved Server was dropped") {
        appTest("pairing-required-unpaired", pairingRequired = true) {
            await("Pair this Device again to use the HTTP Server address")
            screenshot("connect")
            pair()
            gone(PairAgain)
        }
    }

    test("asks to pair again while another Server stays selected") {
        appTest("pairing-required-strip", paired = true, pairingRequired = true) {
            await("Start a Session with E2E Agent")
            await(PairAgain)
            screenshot("strip")
            tap("Pair")
            await("Your agents, on your own Server.")
            gone(PairAgain)
        }
    }

    test("dismissing the pairing notice keeps the Server") {
        appTest("pairing-required-dismiss", paired = true, pairingRequired = true) {
            await(PairAgain)
            tap("Dismiss")
            gone(PairAgain)
            await("Start a Session with E2E Agent")
        }
    }
}
