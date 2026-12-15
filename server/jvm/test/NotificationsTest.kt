package kinuvo.server.jvm

import kinuvo.protocol.device.DeviceOperations
import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.harness.*
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.client.KinuvoClient
import kinuvo.providers.codex.CodexAuth
import kinuvo.server.plugin.PrivateFile
import kinuvo.providers.codex.CodexProvider
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.McpManagement
import kinuvo.server.store.saveServiceConfig
import kinuvo.server.plugin.Notification
import kinuvo.server.plugin.format2.*
import kinuvo.server.store.config
import kinuvo.server.store.serviceConfig
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.plugin.*
import kinuvo.protocol.routine.*
import kinuvo.protocol.service.*
import kinuvo.protocol.session.*
import kinuvo.protocol.settings.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kinuvo.server.Notifications
import kinuvo.server.providers.ModelProviders

private val systemSources = Sources.system()

private class NotificationsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val home = temporaryDirectories.create("harness-notify").toFile()
    val sent = Channel<Notification>(Channel.UNLIMITED)
    inner class NotifierFixture(id: String) : Plugin {
        override val manifest = Manifest(PluginDefinition(id, "Test"), listOf(Contribution.Service(ServiceKind.Notifications, "test")),
            SettingsSchema(listOf(SettingsField("token", "Token", sensitive = true), SettingsField("topic", "Topic"))), PluginAccess(secrets = setOf("token")))
        override suspend fun handle(message: Envelope, call: Call) = message.answer { payload ->
            if (payload is Notify) sent.send(payload.notification)
            Done
        }
    }
}

val NotificationsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { NotificationsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("notifies when a routine finds an mcp server needing sign in") {
            with(it) {
                var signInNeeded: (suspend (AgentId, String) -> Unit)? = null
                val plugin = object : ServerPlugin {
                    override val definition = kinuvo.protocol.plugin.PluginDefinition("test.notificationstest.1", "Test")
                    override val mcp = object : McpManagement by McpManagement.Unavailable {
                        override fun onSignInNeeded(listener: suspend (agentId: AgentId, server: String) -> Unit) { signInNeeded = listener }
                    }
                }
                val harness = JvmAgentRuntime(Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), plugins = listOf(plugin), inProcess = listOf(NotifierFixture("test.notificationstest.notifier")), sources = systemSources)
                harness.files.saveServiceConfig(ServiceKind.Notifications, ServiceSettings("test", emptyMap()))
                val server = JvmServerHost(harness)
                server.start("127.0.0.1", 0, schedule = false)
                try {
                    signInNeeded!!(AgentId("default"), "linear")
                    assertEquals("MCP server 'linear' needs sign-in", withTimeout(5_000) { sent.receive() }.title)
                } finally {
                    server.stop()
                }
            }
        }

        test("notifies when no client in the foreground watches") {
            with(it) {
                val model = scriptedModel { _, _ -> flowOf(StreamFrame.TextDelta("All done"), StreamFrame.End()) }
                val plugin = NotifierFixture("test.notificationstest.2")
                val harness = JvmAgentRuntime(Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), modelFactory = { model }, plugins = emptyList(), inProcess = listOf(plugin), sources = systemSources)
                val server = JvmServerHost(harness)
                val port = server.start("127.0.0.1", 0, schedule = false)
                val phone = KinuvoClient("http://127.0.0.1:$port", "phone", server.auth.sessionToken(), timeZone = "UTC")
                try {
                    withTimeout(10_000) { phone.connect() }
                    assertEquals("No paired Device receives pushes yet", phone.call(ServiceOperations.Test, TestServiceParams(ServiceKind.Notifications)).error)
                    assertEquals("Pick a provider first", phone.call(ServiceOperations.Test, TestServiceParams(ServiceKind.Notifications, ServiceSettings(push = false))).error)
                    phone.call(ServiceOperations.Save, SaveServiceParams(ServiceKind.Notifications, ServiceSettings("test", mapOf("topic" to "t")), mapOf("token" to SecretUpdate.Replace("tk"))))
                    assertEquals(mapOf("token" to KnowledgeSettings.SECRET, "topic" to "t"), phone.call(ServiceOperations.Settings, ServiceRef(ServiceKind.Notifications)).settings.options)
                    phone.call(ServiceOperations.Save, SaveServiceParams(ServiceKind.Notifications, ServiceSettings("test", mapOf("topic" to "t2")), mapOf("token" to SecretUpdate.Keep)))
                    assertEquals(ServiceSettings("test"), harness.files.serviceConfig(ServiceKind.Notifications))
                    assertEquals(mapOf("token" to "tk", "topic" to "t2"), harness.files.config().plugins.installations.single().options)
                    val installed = phone.call(PluginOperations.Installations, Unit).installations.single()
                    assertEquals(mapOf("token" to KnowledgeSettings.SECRET, "topic" to "t2"), installed.values)
                    assertEquals(PluginAccess(), installed.approved)
                    assertEquals(installed.requested, phone.call(ServiceOperations.Settings, ServiceRef(ServiceKind.Notifications)).access.getValue("test").pending)
                    val approved = phone.call(PluginOperations.Approve, ApprovePluginParams(installed.instance, installed.requested))
                    assertEquals(installed.requested, approved.approved)
                    assertEquals(PluginAccess(), phone.call(ServiceOperations.Settings, ServiceRef(ServiceKind.Notifications)).access.getValue("test").pending)
                    val replacement = phone.call(ServiceOperations.Save, SaveServiceParams(ServiceKind.Notifications, ServiceSettings("test", mapOf("topic" to "t2")),
                        mapOf("token" to SecretUpdate.Replace("tk2"))))
                    assertEquals(setOf("token"), replacement.configuredSecrets)
                    assertEquals("Token", replacement.providers.single().schema.fields.first().label)
                    assertEquals(KnowledgeSettings.SECRET, replacement.settings.options["token"])
                    phone.call(ServiceOperations.Save, SaveServiceParams(ServiceKind.Notifications, ServiceSettings("test", mapOf("topic" to "t2")),
                        mapOf("token" to SecretUpdate.Keep)))
                    assertEquals("tk2", harness.files.config().plugins.installations.single().options["token"])
                    phone.call(ServiceOperations.Save, SaveServiceParams(ServiceKind.Notifications, ServiceSettings("test", mapOf("topic" to "t2")),
                        mapOf("token" to SecretUpdate.Remove)))
                    assertNull(harness.files.config().plugins.installations.single().options["token"])
                    val sessionId = phone.call(SessionOperations.Create, AgentRef(AgentId("default"))).id
                    phone.call(SessionOperations.Subscribe, SubscribeParams(AgentId("default"), sessionId))
                    suspend fun turn() = coroutineScope {
                        val idle = async(start = CoroutineStart.UNDISPATCHED) { phone.events(SessionOperations.SessionChanged).filter { it.id == sessionId && it.status == SessionStatus.Idle }.first() }
                        phone.call(ChatOperations.Send, SendParams(AgentId("default"), sessionId, "hi"))
                        withTimeout(10_000) { idle.await() }
                    }
                    turn()
                    assertNull(withTimeoutOrNull(500) { sent.receive() })

                    phone.call(DeviceOperations.Presence, PresenceParams(active = false))
                    turn()
                    val n = withTimeout(5_000) { sent.receive() }
                    assertEquals(listOf("Kinuvo", "All done", sessionId), listOf(n.title, n.body, n.sessionId))

                    assertEquals("Sent", phone.call(ServiceOperations.Test, TestServiceParams(ServiceKind.Notifications, input = "ping")).summary)
                    assertEquals("ping", withTimeout(5_000) { sent.receive() }.body)
                } finally {
                    phone.close()
                    server.stop()
                }
            }
        }

        test("a routine run in the users session is not told as a reply") {
            with(it) {
                val plugin = NotifierFixture("test.notificationstest.3")
                val harness = JvmAgentRuntime(Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), plugins = emptyList(), inProcess = listOf(plugin), sources = systemSources)
                harness.saveServiceOrThrow(ServiceKind.Notifications, ServiceSettings("test"))
                val agent = harness.store.agents().single()
                val session = harness.newSession(agent).id
                harness.store.append(agent.id, session, SessionEntry.AssistantMessage("Nothing today"))
                var routine: RoutineRef? = RoutineRef("hb", "Heartbeat")
                val notifications = Notifications(harness, this, routineOf = { routine })
                notifications.on(agent.id, session, AgentEvent.RunFinished(RunId("r1")))
                assertNull(withTimeoutOrNull(500) { sent.receive() })
                notifications.on(agent.id, session, AgentEvent.InteractionRequested(PendingInteraction.Questions(InteractionId("q1"), ToolCallId("f1"), "Which flight?", emptyList())))
                assertEquals(listOf("Kinuvo has questions", "Which flight?"), withTimeout(5_000) { sent.receive() }.let { listOf(it.title, it.body) })
                routine = null
                notifications.on(agent.id, session, AgentEvent.RunFinished(RunId("r2")))
                assertEquals("Nothing today", withTimeout(5_000) { sent.receive() }.body)
            }
        }
    }
}
