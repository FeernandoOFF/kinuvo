package kinuvo.server

import kinuvo.sources.system

import kinuvo.sources.Sources

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.server.tasks.saveTasksOrThrow
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.ProviderAdmin
import kinuvo.server.plugin.ProviderPlugin
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.deleteTree
import kinuvo.harness.builtin.plugin.*
import kinuvo.server.plugin.*
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.store.*
import kinuvo.server.voice.VoiceConfig
import kinuvo.server.voice.VoiceProviderConfig
import kinuvo.protocol.board.*
import kinuvo.protocol.knowledge.*
import arrow.core.raise.either
import kinuvo.protocol.plugin.*
import kinuvo.protocol.voice.*
import kotlin.test.*
import kotlin.uuid.Uuid
import kotlinx.datetime.TimeZone
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory

private class ServerInstallationTestFixture {
    val home = Path(SystemTemporaryDirectory, "server-installation-${Uuid.random()}")

    fun cleanup() = deleteTree(home)
}

val ServerInstallationTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ServerInstallationTestFixture() } closeWith { cleanup() } asContextForEach {
        test("installs voice parts without resolving keys or calling providers", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val files = AgentFiles(home)
                    files.updateConfig { it.copy(voice = VoiceConfig(synthesis =
                        VoiceProviderConfig(model = "test", apiKey = "\${UNRESOLVED_VOICE_KEY}"))) }
                    val dependencies = ServerInstallation.assemble(files, sources = Sources.system(), database = inMemoryDatabase)
                    try {
                        assertEquals(VoiceSetup(synthesizer = true), testRuntime(dependencies).voice.setup)
                        files.updateConfig { it.copy(timezone = "Europe/Dublin") }
                        assertNotNull(files.config().voice.synthesis)
                    } finally { dependencies.resources.close() }
                }
            }
        }

        test("opens the Kinuvo database in the home and closes it on shutdown") {
            with(it) {
                val dependencies = ServerInstallation.assemble(AgentFiles(home), sources = Sources.system())
                val database = assertNotNull(dependencies.database)
                assertTrue(SystemFileSystem.exists(Path(home, KinuvoDatabase.FILE_NAME)))
                dependencies.resources.close()
                assertFalse(database.isOpen)
            }
        }

        test("a database that fails to open still closes the plugins", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var closed = false
                    val plugin = object : ServerPlugin {
                        override val definition = PluginDefinition("test.serverinstallationtest.database", "Database")
                        override suspend fun close() { closed = true }
                    }
                    assertFailsWith<IllegalStateException> {
                        ServerInstallation.assemble(AgentFiles(home), plugins = listOf(plugin), sources = Sources.system(), database = { error("No database") })
                    }
                    assertTrue(closed)
                }
            }
        }

        test("a plugins live calls reach the voice providers", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val calls = object : LiveCallProvider {
                        override suspend fun available() = true
                        override suspend fun start(context: VoiceContext, offerSdp: String): LiveCallStart = error("Not started")
                    }
                    val plugin = object : ServerPlugin {
                        override val definition = PluginDefinition("test.serverinstallationtest.live", "Live")
                        override val liveCalls = calls
                    }
                    val dependencies = ServerInstallation.assemble(AgentFiles(home), plugins = listOf(plugin), sources = Sources.system(), database = inMemoryDatabase)
                    try {
                        assertSame(calls, dependencies.voice.liveCalls)
                        assertEquals(VoiceSetup(liveCalls = true), dependencies.voice.setup)
                    } finally { dependencies.resources.close() }
                }
            }
        }

        test("duplicate named instances fail during assembly and close their resources", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var closes = 0
                    fun plugin() = object : ServerPlugin {
                        override val definition = PluginDefinition("example.plugin", "Example")
                        override suspend fun close() { closes++ }
                    }
                    assertFailsWith<IllegalArgumentException> { ServerInstallation.assemble(AgentFiles(home), plugins = listOf(plugin(), plugin()), sources = Sources.system(), database = inMemoryDatabase) }
                    assertEquals(2, closes)
                }
            }
        }

        test("failed assembly closes installed plugins once", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var closes = 0
                    val plugin = object : ProviderPlugin {
                        override val definition = kinuvo.protocol.plugin.PluginDefinition("test.serverinstallationtest.2", "Test")
                        override val providerAdmins: List<ProviderAdmin> get() = error("Assembly failed")
                        override suspend fun close() { closes++ }
                    }
                    assertFailsWith<IllegalArgumentException> { ServerInstallation.assemble(AgentFiles(home), plugins = listOf(plugin, plugin), sources = Sources.system(), database = inMemoryDatabase) }
                    assertEquals(1, closes)
                }
            }
        }

        test("installation retains server identity and configuration on disk", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val files = AgentFiles(home)
                    var dependencies = ServerInstallation.assemble(files, sources = Sources.system(), database = inMemoryDatabase)
                    val id = dependencies.serverId
                    try {
                        val runtime = testRuntime(dependencies)
                        runtime.timeZone = TimeZone.of("Europe/Dublin")
                        runtime.saveTasksOrThrow(TasksSettings(pollMinutes = 17))
                        either { runtime.saveKnowledgeSettings(KnowledgeSettings(reflection = false)) }.getOrNull()!!
                    } finally { dependencies.resources.close() }
                    dependencies = ServerInstallation.assemble(files, sources = Sources.system(), database = inMemoryDatabase)
                    try {
                        assertEquals(id, dependencies.serverId)
                        assertEquals(TimeZone.of("Europe/Dublin"), dependencies.settings.timeZone)
                        assertEquals(17, dependencies.settings.tasksSetup().settings.pollMinutes)
                        assertFalse(dependencies.settings.reflectionEnabled)
                    } finally { dependencies.resources.close() }
                }
            }
        }
    }
}
