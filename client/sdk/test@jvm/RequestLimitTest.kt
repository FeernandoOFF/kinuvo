@file:kinuvo.testing.RealTime

package kinuvo.client

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.MAX_CONCURRENT_REQUESTS
import kinuvo.protocol.agent.AgentOperations
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

val RequestLimitTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("HTTP calls keep a slot free for cancellation") {
        withTimeout(10_000) {
            val f = ClientHttpFixture()
            val entered = Channel<Unit>(Channel.UNLIMITED)
            val release = Channel<Unit>(Channel.UNLIMITED)
            val open = AtomicInteger()
            val most = AtomicInteger()
            f.operation = { name, _ ->
                if (name == AgentOperations.List.name) {
                    most.accumulateAndGet(open.incrementAndGet(), ::maxOf)
                    entered.send(Unit)
                    release.receive()
                    open.decrementAndGet()
                    "[]"
                } else "{}"
            }
            val client = f.client()
            try {
                client.connect()
                val calls = List(MAX_CONCURRENT_REQUESTS * 2) { async { client.call(AgentOperations.List, Unit) } }
                repeat(MAX_CONCURRENT_REQUESTS - 1) { entered.receive() }
                assertEquals(MAX_CONCURRENT_REQUESTS - 1, most.get())
                repeat(MAX_CONCURRENT_REQUESTS * 2) { release.send(Unit) }
                calls.awaitAll()
                assertTrue(most.get() < MAX_CONCURRENT_REQUESTS)
            } finally { client.dispose(); f.close() }
        }
    }
}
