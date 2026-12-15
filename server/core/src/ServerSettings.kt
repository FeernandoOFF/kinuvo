package kinuvo.server

import arrow.core.raise.Raise
import kinuvo.server.plugin.Notifier
import kinuvo.server.plugin.WebSearch
import kinuvo.protocol.board.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.model.*
import kinuvo.protocol.service.*
import kinuvo.protocol.settings.*
import kotlinx.datetime.TimeZone
import kinuvo.server.store.ReflectionConfig
import kinuvo.server.plugins.InProcessPlugins
import kinuvo.server.plugins.InstallationStore
import kinuvo.server.plugins.Installations

interface ServerSettings {
    var liveVoiceEnabled: Boolean
        get() = false
        set(value) { error("Live voice settings are unavailable") }
    var imageModel: ProviderModelRef?
        get() = null
        set(value) { error("Image model settings are unavailable") }
    var timeZone: TimeZone
    val reflectionEnabled: Boolean
    val reflectionModel: ReflectionConfig get() = ReflectionConfig()
    val reflectionPrompt: String
    /** What Settings can set up on this Server, for its capabilities. */
    val integrations: Map<Integration, Set<String>> get() = emptyMap()
    fun tasksSetup(): TasksSetup
    context(_: Raise<TaskError>)
    suspend fun saveTasksSettings(s: TasksSettings, secretUpdates: Map<String, SecretUpdate> = emptyMap()): TasksSetup
    /** Every list of [ref]'s provider, with its draft settings when given. */
    context(_: Raise<TaskError>)
    suspend fun taskProviderLists(ref: TaskProviderRef): List<TaskListInfo>
    fun knowledgeSetup(): KnowledgeSetup
    context(_: Raise<KnowledgeError>)
    fun saveKnowledgeSettings(s: KnowledgeSettings): KnowledgeSetup
    suspend fun testKnowledge(s: KnowledgeSettings): KnowledgeTestResult
    fun serviceSetup(kind: ServiceKind): ServiceSetup
    context(_: Raise<ServiceError>)
    fun saveService(kind: ServiceKind, s: ServiceSettings, secretUpdates: Map<String, SecretUpdate> = emptyMap()): ServiceSetup
    suspend fun testService(p: TestServiceParams): ServiceTestResult
    fun webSearch(): WebSearch?
    fun notifier(): Notifier?
    /** Whether Notifications are also pushed to paired Devices. */
    val pushNotifications: Boolean get() = true
    /** Plugin installation instances, with their settings and approved access. */
    val installations: Installations get() = Installations(InProcessPlugins(), InstallationStore.Memory())
}
