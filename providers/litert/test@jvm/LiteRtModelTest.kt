package kinuvo.providers.litert

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import kinuvo.testing.onlyIfEnv
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.models.ModelFiles
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.*

/** Runs a real model; set KINUVO_TEST_LITERT_MODEL to a downloaded Qwen3-0.6B `.litertlm` file. */
private class LiteRtModelTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val LiteRtModelTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { LiteRtModelTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("calls a tool then answers with its result", testConfig = TestConfig.onlyIfEnv("KINUVO_TEST_LITERT_MODEL", expected = null)) {
            with(it) {
                val file = File(System.getenv("KINUVO_TEST_LITERT_MODEL"))
                val home = temporaryDirectories.create("kinuvo-litert").toFile()
                try {
                    val model = localModels.single { it.id == "qwen3-0.6b" }
                    val folder = File(home, "local-models/${model.id}").apply { mkdirs() }
                    Files.createLink(File(folder, model.file).toPath(), file.toPath())
                    File(folder, ".verified").writeText(ModelFiles(File(home, "local-models"), Sources.system().dispatchers.io).receipt(model.download, folder))
                    val provider = LiteRtProvider(home, Sources.system().dispatchers.io)
                    assertTrue(provider.availability(model.id).actionable)
                    val agent = provider.model(AgentConfig(provider = "local", model = model.id))
                    val weather = ToolDescriptor("get_weather", "Gets the current weather for a city",
                        requiredParameters = listOf(ToolParameterDescriptor("city", "City name", ToolParameterType.String)))
                    val asked = prompt("weather") { system("You are a helpful assistant. Use tools when useful."); user("What's the weather in Monterrey right now?") }
                    val call = agent.executor.execute(asked, agent.model, listOf(weather)).parts.filterIsInstance<MessagePart.Tool.Call>().single()
                    assertEquals("get_weather", call.tool)
                    val answered = asked.withMessages { it + Message.Assistant(listOf(call), ai.koog.prompt.message.ResponseMetaInfo.Empty) +
                        Message.User(listOf(MessagePart.Tool.Result(call.id, call.tool, """{"celsius":31,"sky":"sunny"}""")), RequestMetaInfo.Empty) }
                    val reply = agent.executor.execute(answered, agent.model, listOf(weather)).textContent()
                    println("LiteRT reply: $reply")
                    assertContains(reply, "31")
                    provider.close()
                } finally { home.deleteRecursively() }
            }
        }

        test("closing stops a download", testConfig = TestConfig.onlyIfEnv("KINUVO_TEST_LITERT_MODEL", expected = null)) {
            with(it) {
                val home = temporaryDirectories.create("kinuvo-litert-close").toFile()
                try {
                    val provider = LiteRtProvider(home, Sources.system().dispatchers.io)
                    val downloads = requireNotNull(provider.downloads)
                    val model = downloads.state().models.firstOrNull { it.supported } ?: return@test
                    downloads.download(model.id)
                    provider.close()
                    assertNull(downloads.state().downloading)
                } finally { home.deleteRecursively() }
            }
        }
    }
}
