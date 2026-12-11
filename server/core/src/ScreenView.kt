package kinuvo.server

import kinuvo.server.plugin.ScreenGate
import kinuvo.server.plugin.checkScreen
import kinuvo.protocol.screen.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException

/** One viewer retains one sent sample and one latest sample, independently of other viewers. */
class ScreenView(private val screen: ScreenRef, private val subscription: String, private val epoch: String,
    private val maxImageBytes: Int = 4 * 1024 * 1024) {
    private val lock = Mutex()
    private var nextFrame = 0L
    private var nextInput = 0L
    private var pending: ScreenSample? = null
    private var sent: ScreenFrame? = null
    private var displayed: ScreenFrame? = null
    private var closed = false

    suspend fun offer(sample: ScreenSample) = lock.withLock {
        if (!closed && sample.image.length <= maxImageBytes && sample.width > 0 && sample.height > 0) pending = sample
    }

    suspend fun poll(): ScreenFrame? = lock.withLock {
        if (closed || sent != null) return@withLock null
        val sample = pending ?: return@withLock null
        pending = null
        ScreenFrame(screen, subscription, epoch, ++nextFrame, sample).also { sent = it }
    }

    suspend fun ack(ack: ScreenFrameAck) = lock.withLock {
        checkScreen(!closed && matches(ack, sent)) { "Unknown frame acknowledgement" }
        displayed = sent
        sent = null
    }

    suspend fun close() = lock.withLock { closed = true; pending = null; sent = null; displayed = null }

    suspend fun input(holder: String, input: ScreenInput, gate: ScreenGate,
        apply: suspend (ScreenAction) -> Unit): ScreenInputResult = gate.input(holder, input.generation) {
        lock.withLock {
            checkScreen(!closed && matches(input.frame, displayed) && input.geometry == displayed?.sample?.geometry) { "Display a current frame before input" }
            // New geometry invalidates input even when a newer image has not reached the client yet.
            checkScreen(pending?.geometry.let { it == null || it == input.geometry } && sent?.sample?.geometry.let { it == null || it == input.geometry }) { "Screen geometry changed" }
            require(input.sequence == nextInput && input.actions.size in 1..32) { "Invalid input sequence or batch size" }
            nextInput++
            val sample = requireNotNull(displayed).sample
            input.actions.forEach { action ->
                action.x?.let { require(it in 0 until sample.width) }
                action.y?.let { require(it in 0 until sample.height) }
                action.toX?.let { require(it in 0 until sample.width) }
                action.toY?.let { require(it in 0 until sample.height) }
            }
            var applied = 0
            try {
                input.actions.forEach { action ->
                    val control = gate.state.value
                    checkScreen(control.holder == holder && control.generation == input.generation && !control.suspended && !control.draining) { "Control changed during input" }
                    apply(action)
                    applied++
                }
                ScreenInputResult(applied)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // Nothing applied means nothing to report: a conflict or backend failure is the call's own error.
                if (applied == 0) throw e
                ScreenInputResult(applied, "Input stopped; the next action's outcome may be unknown. Observe before continuing.")
            }
        }
    }

    private fun matches(ack: ScreenFrameAck, frame: ScreenFrame?) = frame != null && ack.subscription == subscription &&
        ack.epoch == epoch && ack.sequence == frame.sequence
}
