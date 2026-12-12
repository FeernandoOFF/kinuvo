package kinuvo.server.rpc

import kinuvo.protocol.connection.ConnectionOperations
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.device.DeviceOperations
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.voice.VoiceOperations
import kinuvo.protocol.surface.SurfaceOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.protocol.artifact.ArtifactOperations
import kinuvo.protocol.operation.Catalog
import kinuvo.protocol.operation.OperationKind
import kinuvo.server.Requirement
import kinuvo.server.ServerRuntime
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class RouteCompletenessTestFixture {
    val declared = Catalog.operations.map { it.name } + ConnectionOperations.Connect.name

    /** Requests the Server sends to a Device, which answers them. */
    val sentToDevices = setOf(DeviceOperations.Read.name) + Catalog.operations.filter { it.kind == OperationKind.DeviceCall }.map { it.name }
}

val RouteCompletenessTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { RouteCompletenessTestFixture() } asContextForEach {
        test("every method has one route or is handled by the runtime") {
            with(it) {
                assertTrue(declared.size > 100, "Found only ${declared.size} methods in the Catalog")
                assertEquals(emptyList(), declared.groupBy { it }.filterValues { it.size > 1 }.keys.toList(), "Method names declared twice")
                val routed = serverRoutes().methods
                val handled = ServerRuntime.handledMethods
                assertEquals(emptyList(), declared.filter { it !in routed && it !in handled && it !in sentToDevices }, "Methods with no route")
                assertEquals(emptySet(), routed.intersect(handled), "Methods both routed and handled by the runtime")
                assertEquals(emptySet(), routed.intersect(sentToDevices), "Methods the Server sends, routed as requests to it")
                assertEquals(emptySet(), (routed + handled) - declared.toSet(), "Routes for methods the Catalog doesn't declare")
            }
        }

        test("every catalog operation is bound with its declared capabilities") {
            with(it) {
                val routes = serverRoutes()
                Catalog.operations.filter { it.name !in ServerRuntime.handledMethods && it.kind != OperationKind.DeviceCall }.forEach { op -> assertEquals(Requirement.of(op.capabilities), routes.requirement(op.name), op.name) }
            }
        }

        test("ordered methods are exactly the connection state ones") {
            with(it) {
                val routes = serverRoutes()
                val expected = setOf(VoiceOperations.CallStart, VoiceOperations.CallPeer, VoiceOperations.CallPause, VoiceOperations.CallResume, VoiceOperations.CallEnd, SessionOperations.Subscribe, SessionOperations.Unsubscribe, ChatOperations.Send, ChatOperations.CancelQueued, ChatOperations.Stop, DeviceOperations.Presence, DeviceOperations.Tools, SurfaceOperations.Catalogs, DeviceOperations.Revoke, DeviceOperations.RotateToken).map { it.name }.toSet() +
                    setOf(ArtifactOperations.WatchState, ArtifactOperations.UnwatchState, ArtifactOperations.SetState).map { it.name }
                assertEquals(expected, routes.methods.filter { routes.ordered(it) }.toSet())
            }
        }

        test("registering a method twice fails") {
            with(it) {
                assertFailsWith<IllegalArgumentException> {
                    routes {
                        bind(DeviceOperations.Presence) { }
                        bind(DeviceOperations.Presence) { }
                    }
                }
            }
        }
    }
}
