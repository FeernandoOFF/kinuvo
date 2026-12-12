package kinuvo.server.rpc

import arrow.core.raise.context.raise
import kinuvo.protocol.computer.ComputerError
import kinuvo.protocol.computer.ComputerOperations

internal fun RouteBuilder.computerRoutes() = with(ComputerOperations) {
    bind(List) { server.computers.list() }
    bind(Watch) { raise(ComputerError.UseWatch) }
    bind(Input) { raise(ComputerError.UseInput) }
    bind(Takeover) { raise(ComputerError.UseControl) }
}
