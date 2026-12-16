@file:RealTime

package kinuvo.testing.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.client.KinuvoClient
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.session.*
import kinuvo.testing.RealTime
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.harness.awaitValue
import kinuvo.testing.onlyIfEnv
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.Socket
import java.net.URI
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Boots the real Server (`testing/fixture-server`) as a separate OS process and talks to it like an app would, over a
 * real HTTP/SSE through `client/sdk`. Opt-in only: runs with `KINUVO_LIVE_SERVER=1` after
 * `./gradlew :testing:fixture-server:installDist` (the `mise test:live-server` task does both); otherwise every case
 * is disabled at discovery. Never run in CI's default suites; see docs/local-testing.md.
 */
private fun fixtureServerScript(): File {
    val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
    val script = File(root, "testing/fixture-server/build/install/fixture-server/bin/fixture-server")
    check(script.isFile) { "Missing $script; run `./gradlew :testing:fixture-server:installDist` first." }
    return script
}

/** The fixture Server process, with what it printed once it was listening and ready to be paired with. */
private class LiveFixture(private val process: Process, val url: String, val pairingCode: String) : AutoCloseable {
    override fun close() {
        process.destroy()
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly()
    }
}

/** Starts the fixture Server on [home] (reused across restarts) and a free port; waits for it to report both. */
private suspend fun startLiveFixture(home: String, scenario: String = "live"): LiveFixture {
    // The generated start script resolves `java` from JAVA_HOME, which this test's own JDK (not necessarily what's
    // on PATH) must match, since Gradle compiles against its own toolchain's bytecode target.
    val process = ProcessBuilder(fixtureServerScript().path, scenario, "--port=0", "--home=$home")
        .redirectErrorStream(true)
        .apply { environment()["JAVA_HOME"] = System.getProperty("java.home") }
        .start()
    var url: String? = null
    var pairingCode: String? = null
    try {
        withContext(Dispatchers.IO) {
            val reader = process.inputStream.bufferedReader()
            withTimeout(30.seconds) {
                while (url == null || pairingCode == null) {
                    val line = reader.readLine() ?: error("fixture-server exited before it was ready")
                    Regex("""listening on (\S+)""").find(line)?.let { url = it.groupValues[1] }
                    Regex("""Pairing code: (\S+)""").find(line)?.let { pairingCode = it.groupValues[1] }
                }
            }
        }
    } catch (e: Throwable) {
        process.destroyForcibly()
        throw e
    }
    return LiveFixture(process, checkNotNull(url), checkNotNull(pairingCode))
}

val LiveServerTest by testSuite(testConfig = TestConfig.onlyIfEnv("KINUVO_LIVE_SERVER")) {
    val agent = AgentId("default")

    test("pairs, sends a message, sees it streamed and persists across a restart", testConfig = TestConfig.testScope(false)) {
        withContext(Dispatchers.Default) {
            TemporaryDirectories().use { directories ->
                val home = directories.create("kinuvo-live-server").toString()
                var savedToken: String? = null

                val session = startLiveFixture(home).use { fixture ->
                    withContext(Dispatchers.IO) {
                        val address = URI(fixture.url)
                        Socket(address.host, address.port).use { socket ->
                            socket.soTimeout = 5_000
                            socket.getOutputStream().write(("GET /ws HTTP/1.1\r\nHost: ${address.authority}\r\n" +
                                "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n" +
                                "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n").toByteArray())
                            val reader = socket.getInputStream().bufferedReader()
                            assertEquals("HTTP/1.1 404 Not Found", reader.readLine())
                            val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                            assertTrue(headers.none { it.startsWith("Upgrade:", ignoreCase = true) })
                        }
                    }
                    val client = KinuvoClient(fixture.url, "live-server-test", pairingCode = fixture.pairingCode, allowCleartext = true, onToken = { savedToken = it })
                    try {
                        client.connect()
                        val session = client.call(SessionOperations.Create, AgentRef(agent)).id
                        client.call(SessionOperations.Subscribe, SubscribeParams(agent, session))
                        val updates = mutableListOf<SessionUpdate>()
                        coroutineScope {
                            val collecting = launch { client.events(SessionOperations.Updates).collect { updates += it } }
                            client.call(ChatOperations.Send, SendParams(agent, session, "Hello"))
                            val ended = awaitValue("the run to end", 1.minutes) {
                                client.call(SessionOperations.History, HistoryParams(agent, session, Int.MAX_VALUE, 1_000))
                                    .map { it.entry }.filterIsInstance<SessionEntry.RunEnded>().firstOrNull()
                            }
                            assertEquals(RunEndOutcome.Completed, ended.outcome)
                            collecting.cancelAndJoin()
                        }
                        assertTrue(updates.isNotEmpty(), "expected at least one session.update push while the run streamed")

                        val history = client.call(SessionOperations.History, HistoryParams(agent, session, Int.MAX_VALUE, 1_000)).map { it.entry }
                        val reply = history.filterIsInstance<SessionEntry.AssistantMessage>().single().text
                        // The fixture Server's scripted model (testing/fixture-server/src/Main.kt) replies with this.
                        assertEquals("Hello from the fixture Server", reply)

                        val listed = client.call(SessionOperations.List, SessionsParams(agent))
                        assertTrue(listed.sessions.any { it.id == session })
                        session
                    } finally { client.close() }
                }

                // Restarts on the same home and reconnects with the token the first pairing handed out, as a Device
                // normally would, instead of pairing again.
                startLiveFixture(home).use { fixture ->
                    val client = KinuvoClient(fixture.url, "live-server-test", token = checkNotNull(savedToken), allowCleartext = true)
                    try {
                        client.connect()
                        val history = client.call(SessionOperations.History, HistoryParams(agent, session, Int.MAX_VALUE, 1_000)).map { it.entry }
                        assertTrue(history.filterIsInstance<SessionEntry.AssistantMessage>().isNotEmpty(), "message history should survive a restart")
                        val listed = client.call(SessionOperations.List, SessionsParams(agent))
                        assertTrue(listed.sessions.any { it.id == session }, "Session should survive a restart")
                    } finally { client.close() }
                }
            }
        }
    }
}
