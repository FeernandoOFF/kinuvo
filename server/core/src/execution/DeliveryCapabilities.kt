package kinuvo.server.execution

import kinuvo.protocol.session.SendDelivery
import kinuvo.protocol.session.SendParams

/** What a harness's Sessions take while a run is in flight, as their `SessionCapabilities` declare it. */
internal data class DeliveryCapabilities(val queue: Boolean, val steer: Boolean) {
    /** Without steer, a Steer or a Turn sent to a running Session queues behind its run. */
    fun admit(params: SendParams): SendParams =
        if (queue && !steer && (params.delivery == SendDelivery.Steer || params.delivery == SendDelivery.Turn)) params.copy(delivery = SendDelivery.QueueIfBusy) else params

    companion object {
        val Builtin = DeliveryCapabilities(queue = true, steer = true)
        val External = DeliveryCapabilities(queue = true, steer = false)
    }
}
