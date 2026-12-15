@file:kinuvo.testing.RealTime

package kinuvo.client

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.http.HttpStatusCode
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.connection.ProtocolRange
import kinuvo.protocol.ProtocolVersion
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.*

val ProtocolMismatchTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("HTTP catalog mismatch retains saved credentials and never tries a socket") {
        val f = ClientHttpFixture()
        f.bootstrap = { HttpStatusCode.Conflict to ProtocolJson.encodeToString(WireError.serializer(), WireError(WireErrorCode.ProtocolMismatch, "Update the Server")) }
        var saved = "saved"
        val client = KinuvoClient("https://test", "Device", token = saved, onToken = { saved = it }, transport = f.transport())
        try {
            withTimeout(5_000) { assertFailsWith<ProtocolMismatchException> { client.connect() } }
            assertEquals("saved", saved)
            val state = assertIs<ConnectionState.Disconnected>(client.state.value)
            assertTrue(state.incompatible)
            assertFalse(state.rejected)
            assertEquals("/auth/device", f.requests.receive().url.encodedPath)
            assertTrue(f.requests.tryReceive().isFailure)
        } finally { client.dispose(); f.close() }
    }
    test("a retried connect shows the mismatch instead of staying offline") {
        val f = ClientHttpFixture()
        f.bootstrap = { HttpStatusCode.Conflict to ProtocolJson.encodeToString(WireError.serializer(), WireError(WireErrorCode.ProtocolMismatch, "Update the Server")) }
        val client = KinuvoClient("https://test", "Device", token = "saved", transport = f.transport())
        try {
            coroutineScope {
                val connecting = launch { client.connect(retry = true) }
                val state = withTimeout(5_000) { client.state.first { it is ConnectionState.Disconnected } }
                assertTrue(assertIs<ConnectionState.Disconnected>(state).incompatible)
                assertFalse(state.rejected)
                connecting.cancel()
            }
        } finally { client.dispose(); f.close() }
    }
    test("the mismatch says which side to update") {
        assertEquals("This Server is too old for this app. Update the Server.", ProtocolMismatchException(ProtocolRange(ProtocolVersion.Minimum - 2, ProtocolVersion.Minimum - 1)).message)
        assertEquals("This app is too old for this Server. Update the app.", ProtocolMismatchException(ProtocolRange(ProtocolVersion.Current + 1, ProtocolVersion.Current + 2)).message)
    }
}
