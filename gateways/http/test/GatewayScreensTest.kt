// Real loopback sockets: Ktor's test engine hands a response to its client only once it completes, so it can't carry a live SSE stream.
@file:RealTime

package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.computer.ComputerResult
import kinuvo.protocol.computer.ComputerScreen
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.DeviceToolStatus
import kinuvo.protocol.device.DeviceToolsParams
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.screen.ScreenControlRequest
import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.screen.ScreenRef
import kinuvo.protocol.screen.ScreenWatch
import kinuvo.testing.RealTime
import kotlin.test.assertEquals
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

val GatewayScreensTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a fresh stream retires the credential's detached stream, so its watches and control are free for the replacement") {
        gateway(StreamLimits(heartbeat = 100.milliseconds)) {
            val token = server.pairDevice("manager")
            transport(token).call(DeviceOperations.Tools, DeviceToolsParams(setOf(DeviceToolKind.Computer)))
            val viewerId = server.auth.devices().single { it.name == "manager" }.id
            server.harness.computers.connect(viewerId) { ComputerResult(DeviceToolStatus.Ready, screen = ComputerScreen("capture", 10, 10, screenshot = "image")) }
            val computer = ScreenRef("computer", viewerId)

            suspend fun <P> call(type: RequestType<P, *>, params: P, stream: String): HttpResponse = http.post("$url/operations/${type.name}") {
                bearerAuth(token)
                header(StreamEvents.StreamHeader, stream)
                setBody(ProtocolJson.encodeToString(type.params, params))
            }

            val first = stream(token)
            val a = first.opened().stream
            repeat(4) { assertEquals(HttpStatusCode.OK, call(ScreenOperations.Watch, ScreenWatch(computer, thumbnail = it > 0), a).status) }
            assertEquals(HttpStatusCode.Conflict, call(ScreenOperations.Watch, ScreenWatch(computer), a).status, "the Device's four watches are spent")
            first.job.cancelAndJoin()
            within { while (paired(token).single { it.name == "manager" }.connected) delay(20.milliseconds) }

            val second = stream(token)
            val b = second.opened().stream
            repeat(4) { assertEquals(HttpStatusCode.OK, call(ScreenOperations.Watch, ScreenWatch(computer, thumbnail = it > 0), b).status, "watch $it") }
            val control = call(ScreenOperations.Control, ScreenControlRequest(computer, 0, take = true), b)
            assertEquals(HttpStatusCode.OK, control.status)
            assertEquals(WireErrorCode.Conflict, WireErrorCode.Conflict)
            first.job.cancelAndJoin()
            second.job.cancelAndJoin()
        }
    }
}
