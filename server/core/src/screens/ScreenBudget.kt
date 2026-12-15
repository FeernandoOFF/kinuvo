package kinuvo.server.screens

import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kinuvo.server.plugin.checkScreen

internal class ScreenBudget {
    private val lock = Lock()
    private val counts = mutableMapOf<String, Int>()
    fun acquire(device: String) = lock.withLock {
        val count = counts[device] ?: 0
        checkScreen(count < 4) { "Too many Screen subscriptions for this Device" }
        counts[device] = count + 1
    }
    fun release(device: String) = lock.withLock {
        val count = counts[device] ?: return@withLock
        if (count <= 1) counts.remove(device) else counts[device] = count - 1
    }
}
