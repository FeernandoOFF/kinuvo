package kinuvo.server.jvm

import arrow.core.getOrElse
import arrow.core.raise.either
import kinuvo.protocol.board.TasksSettings
import kinuvo.protocol.board.TasksSetup
import kinuvo.server.ServerException
import kinuvo.server.ServerSettings

internal suspend fun ServerSettings.trySaveTasks(s: TasksSettings) = either { saveTasksSettings(s) }

internal suspend fun ServerSettings.saveTasks(s: TasksSettings): TasksSetup = trySaveTasks(s).getOrElse { throw ServerException(it) }
