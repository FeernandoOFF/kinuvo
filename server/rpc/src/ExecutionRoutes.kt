package kinuvo.server.rpc

import kinuvo.protocol.execution.ExecutionOperations

internal fun RouteBuilder.executionRoutes() = with(ExecutionOperations) {
    bind(CheckConnection) { server.execution.checkHarness(it) }
    bind(Catalog) { server.execution.catalog() }
    bind(Snapshot) { server.execution.snapshot(it.id) }
    bind(Resume) { server.execution.resume(it.id) }
    bind(Close) { server.execution.closeExecution(it.id) }
    bind(SaveConnection) { server.execution.saveConnection(it) }
    bind(DeleteConnection) { server.execution.deleteConnection(it.id) }
    bind(SaveAgent) { server.execution.registerAgent(it) }
    bind(DeleteAgent) { server.execution.unregisterAgent(it.id) }
    bind(Grant) { server.execution.grant(it) }
    bind(Grants) { server.execution.grants() }
    bind(Revoke) { server.execution.revoke(it.id) }
    bind(Invite) { server.execution.invite(it.id) }
    bind(JoinRemote) { server.execution.joinRemote(it) }
    bind(SaveRemote) { server.execution.saveRemoteLink(it) }
    bind(DiscoverRemote) { server.execution.discoverRemote(it.id) }
    bind(CallRemote) { caller.remoteExecution(it) }
    bind(RemotePolicy) { server.remoteSessions.confirm(requireNotNull(caller.executionToken), it) }
    bind(RemoteAgents) { server.remoteSessions.available(requireNotNull(caller.executionToken)) }
    bind(RemoteCreate) { server.remoteSessions.create(requireNotNull(caller.executionToken), it) }
    bind(RemoteSend) { server.remoteSessions.send(requireNotNull(caller.executionToken), it) }
    bind(RemoteCancel) { server.remoteSessions.cancel(requireNotNull(caller.executionToken), it) }
    bind(RemoteAnswer) { server.remoteSessions.answer(requireNotNull(caller.executionToken), it) }
    bind(RemoteReceipt) { server.remoteSessions.receipt(requireNotNull(caller.executionToken), it) }
    bind(RemoteHistory) { server.remoteSessions.history(requireNotNull(caller.executionToken), it) }
    bindStream(RemoteSession) { server.remoteSessions.open(requireNotNull(caller.executionToken), it) }
}
