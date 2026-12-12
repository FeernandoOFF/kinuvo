package kinuvo.cli

import kinuvo.protocol.service.ServiceOperations
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.service.TestServiceParams

internal class NotifyCommand : ServerCommand("notify", "Send a test notification with the Server's notification settings (Settings → Notifications).") {
    private val message by argument("MESSAGE").optional()

    override suspend fun run() {
        val result = session.call { client.call(ServiceOperations.Test, TestServiceParams(ServiceKind.Notifications, input = message)) }
        echo(result.summary ?: throw CliktError(result.error ?: "Failed"))
    }
}
