package kinuvo.cli

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.context
import kinuvo.server.jvm.JvmAgentRuntime
import kinuvo.server.jvm.JvmServerHost
import kinuvo.client.KinuvoClient
import kinuvo.providers.codex.CodexAuth
import kinuvo.server.plugin.PrivateFile
import kinuvo.server.plugin.TailcatInvite
import kinuvo.server.plugin.TailcatTunnel
import kinuvo.providers.codex.CodexProvider
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlinx.io.files.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kinuvo.server.providers.ModelProviders

private val systemSources = Sources.system()

private class CliTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val home = temporaryDirectories.create("harness-cli").toFile()
}

val CliTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { CliTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("manages the server from the command line") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), sources = systemSources))
                val port = server.start("127.0.0.1", 0, schedule = false)
                val access = object : ServerAccess {
                    override suspend fun <T> use(block: suspend (KinuvoClient) -> T): T {
                        val client = KinuvoClient("ws://127.0.0.1:$port/ws", "cli", server.auth.sessionToken(), timeZone = "UTC")
                        client.connect()
                        return try { block(client) } finally { client.close() }
                    }
                }
                suspend fun kinuvo(vararg args: String): String {
                    val out = StringBuilder()
                    Kinuvo(access).context { echoMessage = { _, message, _, _ -> out.append(message).append('\n') } }.parse(args.toList())
                    return out.toString()
                }
                try {
                    kinuvo("agents", "create", "work", "--name", "Work")
                    assertContains(kinuvo("profile", "list").lines().map { it.split(Regex("\\s+")).take(2) }, listOf("work", "Work"))
                    val created = kinuvo("-a", "work", "cron", "create", "Brief", "Summarize", "--every", "2h", "--approvals", "deny")
                    val id = Regex("Created routine (\\w+)").find(created)!!.groupValues[1]
                    assertContains(kinuvo("-a", "work", "routines", "pause", id), "paused")
                    assertEquals(listOf(id, "Brief", "every", "2h", "paused", "-"), kinuvo("-a", "work", "routines", "list").lines().first { id in it }.split(Regex("\\s+")))
                    kinuvo("-a", "work", "mcp", "add", "fs", "--command", "npx", "--include", "read", "--", "-y", "server", "/tmp")
                    assertEquals("fs agent stdio - npx -y server /tmp", kinuvo("-a", "work", "mcp", "ls").lines()[1].split(Regex("\\s+")).joinToString(" "))
                    kinuvo("-a", "work", "skills", "create", "notes", "--description", "Take notes", "--body", "Write them down", "--shared")
                    assertContains(kinuvo("-a", "work", "skills", "show", "notes"), "Write them down")
                    assertFailsWith<CliktError> { kinuvo("-a", "work", "skills", "remove", "nope") }
                    kinuvo("agents", "delete", "work", "--yes")
                    assertEquals(listOf("default"), server.harness.store.agents().map { it.id.value })
                    val invite = "kinuvo1:" + "a".repeat(140)
                    server.auth.tailcat(object : TailcatTunnel {
                        override fun invite(code: String, payload: String, ttlSeconds: Int, boundPhones: Set<String>) = object : TailcatInvite {
                            override val text = invite
                            override val expiresAt = 0L
                            override val open = true
                            override fun close() = Unit
                        }
                        override fun phoneOf(code: String) = null
                        override fun revoke(phone: String) = Unit
                        override fun close() = Unit
                    })
                    val pair = kinuvo("pair", "--host", "192.168.1.12", "--refresh")
                    assertContains(pair, "kinuvo://pair?server=http%3A%2F%2F192.168.1.12%3A$port&code=")
                    assertContains(pair, "/#pair=")
                    assertContains(pair, "kinuvo://pair?tailcat=kinuvo1%3A")
                    server.auth.tailcat(null)
                    val phone = KinuvoClient("ws://127.0.0.1:$port/ws", "phone", pairingCode = server.auth.currentPairingCode())
                    try {
                        phone.connect()
                        assertContains(kinuvo("devices"), "phone")
                        assertContains(kinuvo("devices", "revoke", "phone"), "Revoked phone")
                        assertEquals(emptyList(), server.auth.devices())
                    } finally { phone.close() }
                } finally {
                    server.stop()
                }
            }
        }

        test("renders service files") {
            with(it) {
                val spec = ServiceSpec("/jdk/bin/java", "/h/.kinuvo/bin/kinuvo.jar", "0.0.0.0", 8787, "/h/.kinuvo/logs/server.log", mapOf("PATH" to "/usr/bin:/opt/homebrew/bin"))
                val plist = Launchd(home).render(spec)
                assertContains(plist, "<string>/h/.kinuvo/bin/kinuvo.jar</string>")
                assertContains(plist, "<key>PATH</key><string>/usr/bin:/opt/homebrew/bin</string>")
                assertContains(plist, "<key>KeepAlive</key><true/>")
                assertContains(plist, "<string>-Dlogback.configurationFile=logback-service.xml</string>")
                assertContains(plist, "<string>-Dkinuvo.log.file=/h/.kinuvo/logs/server.log</string>")
                assertContains(plist, "<key>StandardOutPath</key><string>/h/.kinuvo/logs/service-output.log</string>")
                assertContains(plist, "<key>StandardErrorPath</key><string>/h/.kinuvo/logs/service-output.log</string>")
                val unit = Systemd(home).render(spec)
                assertContains(unit, "ExecStart=\"/jdk/bin/java\" \"-Dlogback.configurationFile=logback-service.xml\" \"-Dkinuvo.log.file=/h/.kinuvo/logs/server.log\" \"-jar\" \"/h/.kinuvo/bin/kinuvo.jar\" \"serve\" \"--host\" \"0.0.0.0\" \"--port\" \"8787\"")
                assertContains(unit, "StandardOutput=append:/h/.kinuvo/logs/service-output.log")
                assertContains(unit, "StandardError=append:/h/.kinuvo/logs/service-output.log")
                assertContains(unit, "Restart=always")
                assertFalse("--computer" in spec.command)
                assertContains(Launchd(home).render(spec.copy(computer = true)), "<string>--computer</string>")
                assertContains(Systemd(home).render(spec.copy(computer = true)), "\"--computer\"")
                val tailscale = spec.copy(host = "127.0.0.1", computer = true, tailscale = true, tailscalePort = 8443)
                assertEquals(listOf("--computer", "--tailscale", "--tailscale-port", "8443"), tailscale.command.takeLast(4))
                assertContains(Launchd(home).render(tailscale), "<string>--tailscale</string>")
                assertContains(Systemd(home).render(tailscale), "\"--tailscale-port\" \"8443\"")
            }
        }
    }
}
