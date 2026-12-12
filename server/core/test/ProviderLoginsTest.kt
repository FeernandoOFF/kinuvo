package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import arrow.core.raise.context.either
import kinuvo.protocol.model.DeviceCode
import kinuvo.protocol.model.ProviderAccount
import kinuvo.server.plugin.ProviderAuth
import kinuvo.server.providers.ModelProvider
import kotlin.test.*

val ProviderLoginsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("starts cancel previous and forward account and consent choices", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val calls = mutableListOf<String>()
            val auth = object : ProviderAuth {
                override suspend fun signIn(redirectUri: String, anotherAccount: Boolean, requestConsent: Boolean): String {
                    calls += "start:$anotherAccount:$requestConsent"
                    return "authorize"
                }
                override suspend fun cancelSignIn() { calls += "cancel" }
                override suspend fun completeSignIn(callbackUrl: String) { calls += "complete" }
                override suspend fun account() = ProviderAccount(false)
                override suspend fun login(show: (DeviceCode) -> Unit) { calls += "device"; show(DeviceCode("url", "code", 0)) }
                override suspend fun logout() { }
            }
            val provider = object : ModelProvider {
                override val id = "codex"
                override val auth = auth
            }
            var changed = 0
            val logins = ProviderLogins(listOf(provider), backgroundScope) { changed++ }
            assertEquals("authorize", either { logins.signIn("codex", "redirect", true, true) }.getOrNull())
            either { logins.cancelSignIn("codex") }
            either { logins.signIn("codex", "redirect") }
            either { logins.completeSignIn("codex", "callback") }
            assertEquals(listOf("cancel", "start:true:true", "cancel", "cancel", "start:false:false", "complete"), calls)
            assertEquals(1, changed)
        }
    }
}
