package kinuvo.server.embedded

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.voice.VoiceOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.client.DirectTransport
import kinuvo.client.KinuvoClient
import kinuvo.providers.codex.CodexAuth
import kinuvo.server.plugin.Keychain
import kinuvo.server.plugin.deleteTree
import kinuvo.server.store.AgentFiles
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

/** A phone's Server offers Device-held live calls through the shared Codex provider once ChatGPT is signed in. */
private class EmbeddedLiveCallsTestFixture {
    val home = Path(SystemTemporaryDirectory, "kinuvo-live-calls-${Uuid.random()}")

    fun cleanup() { deleteTree(home) }

    fun keychain(signedIn: Boolean) = object : Keychain {
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"exp":${(Clock.System.now() + 1.hours).epochSeconds}}""".toByteArray())
        var token: String? = """{"auth_mode":"chatgpt","tokens":{"id_token":"id","access_token":"h.$payload.s","refresh_token":"r","account_id":"acct"}}""".takeIf { signedIn }
        override val name = "test"
        override suspend fun read() = token
        override suspend fun write(token: String) { this.token = token }
        override suspend fun delete() { token = null }
    }

    fun liveCalls(signedIn: Boolean): Boolean = runBlocking {
        withTimeout(10_000) {
            val files = AgentFiles(home)
            val sources = Sources.system()
            val providers = sharedProviders(files, embeddedKeys(files), CodexAuth(sources, store = keychain(signedIn)), { ByteArray(0) })
            val server = EmbeddedServerHost.create(home, plugins = providers.plugins, modelSources = providers.sources, sources = sources)
            val app = KinuvoClient("local://kinuvo", "Pixel", token = server.token, transport = DirectTransport(server.runtime.operations, server.token, backgroundScoped = true))
            try {
                app.connect()
                app.call(VoiceOperations.Setup, Unit).liveCalls
            } finally { app.close(); server.close() }
        }
    }
}

val EmbeddedLiveCallsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { EmbeddedLiveCallsTestFixture() } closeWith { cleanup() } asContextForEach {
        test("signed in owners get live calls") {
            with(it) {
                assertEquals(true, liveCalls(signedIn = true))
            }
        }

        test("signed out owners do not") {
            with(it) {
                assertEquals(false, liveCalls(signedIn = false))
            }
        }
    }
}
