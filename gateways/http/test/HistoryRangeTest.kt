@file:RealTime

package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.execution.ExposureGrant
import kinuvo.protocol.session.HistoryRangeParams
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionOperations
import kinuvo.testing.RealTime
import kotlin.test.assertEquals
import kotlin.test.assertNull

val HistoryRangeTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("range is a Device query with the same authorisation as history") {
        gateway {
            server.pairDevice("manager")
            val device = server.pairDevice("reader")
            val client = transport(device)
            val session = client.call(SessionOperations.Create, AgentRef(Default))
            val params = HistoryRangeParams(Default, session.id, 0, 1, null, 1)
            val page = client.call(SessionOperations.HistoryRange, params)
            assertEquals(1, page.next)
            assertEquals(0, page.entries.single().seq)
            assertEquals(SessionEntry.Started::class, page.entries.single().entry::class)
            assertNull(page.entries.single().runId)
            val grant = server.runtime.remoteLinks.grant(ExposureGrant("friend", setOf(Default)))
            assertEquals(WireErrorCode.Forbidden, post(SessionOperations.HistoryRange, params, grant, null)?.code)
            assertEquals(WireErrorCode.Unauthenticated, post(SessionOperations.HistoryRange, params, "invalid", null)?.code)
            assertEquals(WireErrorCode.InvalidParams, post(SessionOperations.HistoryRange, params.copy(after = 2), device, null)?.code)
            server.harness.log.discard(Default, session.id, setOf(0))
            assertEquals(WireErrorCode.Conflict, post(SessionOperations.HistoryRange, params, device, null)?.code)
        }
    }
}
