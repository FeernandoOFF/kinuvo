package kinuvo.server

import kinuvo.sources.system

import kinuvo.sources.Sources

import kinuvo.server.TaskProviderSettingsTestFixture.Remote
import arrow.core.left
import arrow.core.raise.either
import kinuvo.protocol.board.TaskError
import kinuvo.server.tasks.providerListsOrThrow
import kinuvo.server.tasks.saveTasksOrThrow
import kinuvo.server.tasks.trySaveTasks

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.PluginHost
import kinuvo.server.plugin.deleteTree
import kinuvo.harness.builtin.*
import kinuvo.server.store.*
import kinuvo.server.plugin.ProviderTask
import kinuvo.server.plugin.TaskChange
import kinuvo.server.plugin.TaskList
import kinuvo.server.plugin.TaskApp
import kinuvo.server.plugin.TaskProvider
import kinuvo.protocol.board.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.plugin.*
import kinuvo.protocol.settings.*
import kotlinx.datetime.LocalDate
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.*
import kotlin.uuid.Uuid

private class TaskProviderSettingsTestFixture {
    val files = AgentFiles(Path(SystemTemporaryDirectory, "task-settings-${Uuid.random()}"))

    /** Lists one list named after the token its host gives it. */
    object Remote : TaskProvider {
        override val id = "remote"
        override val name = "Remote"
        override val settings = SettingsSchema(listOf(SettingsField("token", "API token", required = true, sensitive = true)))
        override val hostAccess = PluginAccess(secrets = setOf("token"))
        override fun configured(options: Map<String, String>, host: PluginHost) = object : TaskApp {
            override suspend fun lists() = listOf(TaskList("1", host.secret("token")))
            override suspend fun tasks(listId: String, includeDone: Boolean) = emptyList<ProviderTask>()
            override suspend fun task(id: String): ProviderTask? = null
            override suspend fun create(listId: String, title: String, notes: String, due: LocalDate?) = error("unused")
            override suspend fun update(taskId: String, change: TaskChange) = error("unused")
        }
    }

    inner class PluginFixture : ServerPlugin  {
        override val definition = PluginDefinition("test.tasksettings", "Test")
        override val taskProviders = listOf<TaskProvider>(Remote)
    }
    val plugin = PluginFixture()

     fun cleanup() = deleteTree(files.home)
}

val TaskProviderSettingsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { TaskProviderSettingsTestFixture() } closeWith { cleanup() } asContextForEach {
        test("saves options masks secrets and binds them to the provider", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val installation = ServerInstallation.assemble(files, plugins = listOf(plugin), sources = Sources.system(), database = inMemoryDatabase)
                    try {
                        val server = installation.settings
                        assertEquals("Remote", server.tasksSetup().providers.first { it.id == "remote" }.name)
                        assertEquals(TaskError.Invalid("API token is required").left(), server.trySaveTasks(TasksSettings("remote")).map { })
                        assertEquals(TaskError.Invalid("API token is required").left(), either { installation.tasks.providerLists("remote") }.map { })
                        assertEquals(TaskError.NoProvider("nope", listOf("local", "remote")).left(), either { installation.tasks.providerLists("nope") }.map { })
                        assertEquals(listOf("draft"), server.providerListsOrThrow(TaskProviderRef("remote", emptyMap(), mapOf("token" to SecretUpdate.Replace("draft")))).map { it.name })

                        server.saveTasksOrThrow(TasksSettings("remote"), mapOf("token" to SecretUpdate.Replace("tk_1")))
                        val setup = server.tasksSetup()
                        assertEquals(mapOf("token" to KnowledgeSettings.SECRET), setup.settings.options)
                        assertEquals(setOf("token"), setup.configuredSecrets)
                        assertEquals(listOf("tk_1"), installation.tasks.lists().map { it.name })
                        assertEquals(listOf("tk_1"), server.providerListsOrThrow(TaskProviderRef("remote", emptyMap(), mapOf("token" to SecretUpdate.Keep))).map { it.name })

                        server.saveTasksOrThrow(TasksSettings("remote", pollMinutes = 9), mapOf("token" to SecretUpdate.Keep))
                        assertEquals("tk_1", files.tasksConfig().options["token"])
                        server.saveTasksOrThrow(TasksSettings("remote"), mapOf("token" to SecretUpdate.Replace("\${op://Kinuvo/Remote/token}")))
                        assertEquals(mapOf("token" to "\${op://Kinuvo/Remote/token}"), server.tasksSetup().settings.options)
                        assertEquals("API token is required", assertFailsWith<ServerException> {
                            server.saveTasksOrThrow(TasksSettings("remote"), mapOf("token" to SecretUpdate.Remove))
                        }.message)
                        assertEquals("Use a secret update for sensitive settings", assertFailsWith<ServerException> {
                            server.saveTasksOrThrow(TasksSettings("remote", options = mapOf("token" to "x")))
                        }.message)
                    } finally { installation.resources.close() }
                }
            }
        }
    }
}
