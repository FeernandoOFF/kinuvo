package kinuvo.tailcat

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.coroutineContext

import kinuvo.client.AuthException
import kinuvo.client.ConnectionState
import kinuvo.client.KinuvoClient
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.device.TailcatPayload
import kinuvo.client.tailcatConnection
import kinuvo.server.NetworkListener
import kinuvo.server.NetworkSecurity
import kinuvo.testing.server.TestServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import kotlin.test.*

val TailcatAbiTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("native library accepts calls") {
        if (System.getenv("KINUVO_TAILCAT_CHECK_ABI") != "1") return
        assertEquals("""{"error":"unknown method"}""", nativeCall()("invalid", "{}"))
    }
}
