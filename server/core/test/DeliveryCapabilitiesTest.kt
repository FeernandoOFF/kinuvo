package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SendDelivery
import kinuvo.protocol.session.SendParams
import kinuvo.server.execution.DeliveryCapabilities
import kotlin.test.assertEquals

val DeliveryCapabilitiesTest by testSuite {
    fun params(delivery: SendDelivery) = SendParams(AgentId("a"), null, "hi", submissionId = "s", delivery = delivery)
    fun DeliveryCapabilities.admitted(delivery: SendDelivery) = admit(params(delivery)).delivery

    test("without steer, a Steer or a Turn queues if busy") {
        val external = DeliveryCapabilities.External
        assertEquals(SendDelivery.QueueIfBusy, external.admitted(SendDelivery.Steer))
        assertEquals(SendDelivery.QueueIfBusy, external.admitted(SendDelivery.Turn))
        assertEquals(SendDelivery.Queue, external.admitted(SendDelivery.Queue))
        assertEquals(SendDelivery.QueueIfBusy, external.admitted(SendDelivery.QueueIfBusy))
    }

    test("a steerable Session keeps every delivery as sent") {
        for (delivery in SendDelivery.entries) assertEquals(delivery, DeliveryCapabilities.Builtin.admitted(delivery))
    }

    test("a Session that can't queue either keeps every delivery as sent") {
        for (delivery in SendDelivery.entries) assertEquals(delivery, DeliveryCapabilities(queue = false, steer = false).admitted(delivery))
    }

    test("only the delivery changes") {
        val sent = params(SendDelivery.Steer)
        assertEquals(sent.copy(delivery = SendDelivery.QueueIfBusy), DeliveryCapabilities.External.admit(sent))
    }
}
