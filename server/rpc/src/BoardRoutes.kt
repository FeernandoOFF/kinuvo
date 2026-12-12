package kinuvo.server.rpc

import kinuvo.protocol.board.TaskOperations
import kotlinx.datetime.LocalDate

internal fun RouteBuilder.boardRoutes() = with(TaskOperations) {
    bind(Lists) { server.tasks.lists() }
    bind(List) { server.tasks.all(it.includeDone) }
    bind(Create) { server.tasks.create(it.title, it.list, it.notes, it.due?.let(LocalDate::parse), it.assignee) }
    bind(Update) { server.tasks.update(it.taskId, it.title, it.status, it.assignee, it.due) }
    bind(Settings) { server.settings.tasksSetup() }
    bind(SaveSettings) { server.settings.saveTasksSettings(it.settings, it.secretUpdates) }
    bind(ProviderLists) { server.settings.taskProviderLists(it) }
    bind(Authorize) { server.tasks.authorize(it.provider) }
}
