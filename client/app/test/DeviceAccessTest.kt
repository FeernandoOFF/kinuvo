package kinuvo.app

import kinuvo.app.DeviceAccessTestFixture.Prefs
import kinuvo.app.DeviceAccessTestFixture.Reader

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.connection.*
import kinuvo.app.device.*

import kinuvo.protocol.*
import kinuvo.protocol.device.*
import kinuvo.client.KinuvoClient
import kotlinx.coroutines.*
import kotlin.test.*

private class DeviceAccessTestFixture {
    class Prefs : Preferences {
        val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun set(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
        override fun clear() = values.clear()
    }
    class Reader : DeviceReader {
        override val kinds = listOf("Contacts")
        var callback: ((String) -> Unit)? = null
        override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
        override fun read(requestJson: String, completion: (String) -> Unit) { callback = completion }
    }
}

val DeviceAccessTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { DeviceAccessTestFixture() } asContextForEach {
        test("access defaults off and is saved per server", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val prefs = Prefs()
                    val reader = Reader()
                    val access = DeviceAccess(prefs, reader)
                    val client = KinuvoClient("http://unused", "test")
                    try {
                        access.attach("one", client)
                        assertTrue(access.tools("one").isEmpty())
                        access.setEnabled(DeviceToolKind.Contacts, true)
                        assertEquals(setOf(DeviceToolKind.Contacts), access.tools("one"))
                        assertTrue(access.tools("two").isEmpty())
                        assertEquals(access.tools("one"), DeviceAccess(prefs, reader).tools("one"))
                    } finally { client.close() }
                }
            }
        }

        test("abandoned authorization does not block or enable another server", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val access = DeviceAccess(Prefs(), Reader())
                    val client = KinuvoClient("http://unused", "test")
                    try {
                        access.attach("one", client)
                        val abandoned = access.authorizing(DeviceToolKind.Contacts)
                        access.cancelAuthorization()
                        assertNull(access.state.value.busy)
                        access.authorized(abandoned, null)
                        assertTrue(access.tools("one").isEmpty())
                        val switched = access.authorizing(DeviceToolKind.Contacts)
                        access.attach("two", client)
                        access.authorized(switched, null)
                        assertTrue(access.tools("two").isEmpty())
                        val current = access.authorizing(DeviceToolKind.Contacts)
                        access.authorized(switched, "Denied")
                        assertEquals(DeviceToolKind.Contacts, access.state.value.busy)
                        access.authorized(current, null)
                        assertEquals(setOf(DeviceToolKind.Contacts), access.tools("two"))
                    } finally { client.close() }
                }
            }
        }

        test("granting with no server attached stops requesting", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val access = DeviceAccess(Prefs(), Reader())
                    access.authorized(access.authorizing(DeviceToolKind.Contacts), null)
                    assertNull(access.state.value.busy)
                }
            }
        }

        test("disabling during a read withholds the result", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val reader = Reader()
                    val access = DeviceAccess(Prefs(), reader)
                    val client = KinuvoClient("http://unused", "test")
                    try {
                        access.attach("one", client)
                        access.setEnabled(DeviceToolKind.Contacts, true)
                        val result = async(start = CoroutineStart.UNDISPATCHED) { access.read("one", DeviceToolRequest(DeviceToolKind.Contacts, query = "Ada")) }
                        access.setEnabled(DeviceToolKind.Contacts, false)
                        reader.callback!!.invoke(ProtocolJson.encodeToString(DeviceToolResult.serializer(), DeviceToolResult(DeviceToolStatus.Ready)))
                        assertEquals(DeviceToolStatus.Denied, result.await().status)
                    } finally { client.close() }
                }
            }
        }
    }
}
