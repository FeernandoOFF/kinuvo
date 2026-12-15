@file:kinuvo.testing.RealTime

package kinuvo.client

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.surface.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonElement
import kotlin.test.*

val SurfaceCatalogsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("catalogs finish registration before calls on each fresh HTTP stream") {
        withTimeout(10_000) {
            val f = ClientHttpFixture()
            val registrations = Channel<JsonElement>(Channel.UNLIMITED)
            val release = Channel<Unit>(Channel.UNLIMITED)
            val catalogs = listOf(UiCatalog("test", description = "x".repeat(30_000)))
            f.operation = { name, params ->
                when (name) {
                    SurfaceOperations.Catalogs.name -> { registrations.send(params); release.receive(); "{}" }
                    AgentOperations.List.name -> "[]"
                    else -> "{}"
                }
            }
            val client = KinuvoClient("https://test", "Device", token = "saved", uiCatalogs = catalogs, transport = f.transport())
            try {
                val connecting = async { client.connect() }
                repeat(2) { attempt ->
                    val body = f.bodies.receive()
                    assertEquals(catalogs, ProtocolJson.decodeFromJsonElement(SurfaceOperations.Catalogs.params, registrations.receive()).catalogs)
                    val call = async { client.call(AgentOperations.List, Unit) }
                    yield()
                    assertFalse(call.isCompleted)
                    release.send(Unit)
                    call.await()
                    if (attempt == 0) { connecting.await(); body.close() }
                }
            } finally { client.dispose(); f.close() }
        }
    }
}
