package kinuvo.app.connection

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.push.WebPush
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.push.PushMessage
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kotlin.test.assertEquals
import kotlin.test.assertNull

private class Prefs : Preferences {
    private val values = mutableMapOf<String, String>()
    override fun get(key: String) = values[key]
    override fun set(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
    override fun clear() = values.clear()
}

private class PushKeysTestFixture {
    val prefs = Prefs()
    val keys = PushKeys(prefs)

    fun push(message: PushMessage, keys: PushKeys = this.keys): String {
        val subscription = keys.subscription("https://relay/fcm/token")
        val json = ProtocolJson.encodeToString(PushMessage.serializer(), message)
        return WebPush.base64(WebPush.encrypt(json.toByteArray(), WebPush.base64(subscription.p256dh), WebPush.base64(subscription.auth)))
    }
}

val PushKeysTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { PushKeysTestFixture() } asContextForEach {
        test("opens a Notification sealed to its subscription") {
            with(it) {
                val message = PushMessage("Ada needs an Approval", "shell: rm -rf build", AgentId("ada"), SessionId("s1"), urgent = true)
                assertEquals(message, keys.open(push(message)))
                assertEquals("kinuvo://chat/ada/s1", message.link)
                assertEquals("kinuvo://chat/ada/s1?server=home", message.copy(serverId = "home").link)
            }
        }

        test("keeps its keys across launches") {
            with(it) {
                assertEquals(keys.subscription("e"), PushKeys(prefs).subscription("e"))
                assertEquals("Done", PushKeys(prefs).open(push(PushMessage("Done", "")))?.title)
            }
        }

        test("channel changes keep the same endpoint and encryption keys") {
            with(it) {
                val subscription = keys.subscription("e")
                assertEquals(subscription.copy(activity = false), keys.subscription("e", activity = false))
                assertEquals(subscription.copy(urgent = false), keys.subscription("e", urgent = false))
            }
        }

        test("drops what it can't open") {
            with(it) {
                assertNull(keys.open(push(PushMessage("x", ""), PushKeys(Prefs()))))
                assertNull(keys.open("not a record"))
                assertNull(PushMessage("x", "").link)
            }
        }
    }
}
