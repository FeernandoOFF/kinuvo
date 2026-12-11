package kinuvo.server.tasks

import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.raise.either
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.board.TaskError
import kinuvo.protocol.board.TaskInfo
import kinuvo.protocol.board.TaskListInfo
import kinuvo.protocol.board.TaskProviderRef
import kinuvo.protocol.board.TaskStatus
import kinuvo.protocol.board.TasksSettings
import kinuvo.protocol.board.TasksSetup
import kinuvo.protocol.settings.SecretUpdate
import kinuvo.server.ServerException
import kinuvo.server.ServerSettings
import kotlinx.datetime.LocalDate

suspend fun Tasks.tryCreate(title: String, list: String? = null, notes: String = "", due: LocalDate? = null, assignee: AgentId? = null): Either<TaskError, TaskInfo> =
    either { create(title, list, notes, due, assignee) }

suspend fun Tasks.tryUpdate(id: String, title: String? = null, status: TaskStatus? = null, assignee: AgentId? = null, due: String? = null): Either<TaskError, TaskInfo> =
    either { update(id, title, status, assignee, due) }

suspend fun Tasks.tryGet(id: String): Either<TaskError, TaskInfo> = either { get(id) }

suspend fun Tasks.createOrThrow(title: String, list: String? = null, notes: String = "", due: LocalDate? = null, assignee: AgentId? = null): TaskInfo =
    tryCreate(title, list, notes, due, assignee).getOrElse { throw ServerException(it) }

suspend fun Tasks.updateOrThrow(id: String, title: String? = null, status: TaskStatus? = null, assignee: AgentId? = null, due: String? = null): TaskInfo =
    tryUpdate(id, title, status, assignee, due).getOrElse { throw ServerException(it) }

suspend fun Tasks.getOrThrow(id: String): TaskInfo = tryGet(id).getOrElse { throw ServerException(it) }

suspend fun ServerSettings.trySaveTasks(s: TasksSettings, secretUpdates: Map<String, SecretUpdate> = emptyMap()): Either<TaskError, TasksSetup> =
    either { saveTasksSettings(s, secretUpdates) }

suspend fun ServerSettings.saveTasksOrThrow(s: TasksSettings, secretUpdates: Map<String, SecretUpdate> = emptyMap()): TasksSetup =
    trySaveTasks(s, secretUpdates).getOrElse { throw ServerException(it) }

suspend fun ServerSettings.tryProviderLists(ref: TaskProviderRef): Either<TaskError, List<TaskListInfo>> = either { taskProviderLists(ref) }

suspend fun ServerSettings.providerListsOrThrow(ref: TaskProviderRef): List<TaskListInfo> = tryProviderLists(ref).getOrElse { throw ServerException(it) }
