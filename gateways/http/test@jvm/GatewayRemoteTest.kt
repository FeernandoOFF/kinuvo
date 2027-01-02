@file:RealTime

package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.PolicyCeiling
import kinuvo.protocol.execution.RemoteCreateParams
import kinuvo.protocol.execution.RemoteSendParams
import kinuvo.protocol.execution.RemoteSessionDelta
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.approval.ChangePreview
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.execution.ExposureGrant
import kinuvo.protocol.runtime.*
import kinuvo.protocol.session.*
import kinuvo.protocol.tool.ToolNames
import kinuvo.server.ConnectionSecurity
import kinuvo.sources.Sources
import kinuvo.sources.system
import kinuvo.testing.RealTime
import kinuvo.testing.server.TestServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.milliseconds

private fun remoteView(session: SessionId) = listOf(ViewRequest("remote", ExecutionOperations.RemoteSession.name,
    ProtocolJson.encodeToJsonElement(SubscribeParams.serializer(), SubscribeParams(Default, session))))

val GatewayRemoteTest by testSuite(testConfig = TestConfig.testScope(false)) {
    for (live in listOf(false, true)) for (change in listOf("revoke", "expire", "narrow")) test("$change closes a grant Session view while ${if (live) "live" else "idle"}") {
        val now = AtomicLong(1000)
        val sources = Sources.system().copy(clock = object : Clock { override fun now() = Instant.fromEpochMilliseconds(now.get()) })
        gateway(start = { TestServer.start(sources = sources, security = ConnectionSecurity(validationIntervalMillis = 10)) }) {
            val token = server.runtime.remoteLinks.grant(ExposureGrant("friend", setOf(Default), 2000))
            val session = transport(token).call(ExecutionOperations.RemoteCreate, RemoteCreateParams(Default, PolicyCeiling(tolerance = "full"))).id
            val stream = RawStream(scope, http, url, token, emptyList(), views = remoteView(session))
            stream.opened()
            stream.next(StreamEvents.Snapshot)
            if (live) {
                server.harness.log.publish(Default, session, AgentEvent.RunStarted(RunId("running")))
                stream.next(StreamEvents.Delta)
            }
            when (change) {
                "revoke" -> server.runtime.remoteLinks.revoke("friend")
                "expire" -> now.set(2000)
                else -> server.runtime.remoteLinks.grant(ExposureGrant("friend", setOf(AgentId("other")), 3000))
            }
            assertEquals(WireErrorCode.Unauthenticated, ProtocolJson.decodeFromString(WireError.serializer(), stream.next(StreamEvents.Closed).data).code)
            within { stream.job.join() }
        }
    }

    test("a dropped remote send response and concurrent retries retain one queued admission") {
        val hold = CompletableDeferred<Unit>()
        val admitted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = AtomicBoolean(true)
        gateway(start = { TestServer.start(script = { on("hold") { reply("done", after = hold) }; on("later") { reply("done") } }) },
            runtime = { original -> object : OperationRuntime by original {
                override suspend fun invoke(operation: String, params: JsonElement, credential: Credential, stream: String?, request: String?): Outcome<JsonElement> {
                    val result = original.invoke(operation, params, credential, stream, request)
                    if (operation == ExecutionOperations.RemoteSend.name &&
                        ProtocolJson.decodeFromJsonElement(RemoteSendParams.serializer(), params).input.submissionId == "dropped" && first.compareAndSet(true, false)) {
                        admitted.complete(Unit)
                        release.await()
                    }
                    return result
                }
            } }) {
            try {
                val token = server.runtime.remoteLinks.grant(ExposureGrant("friend", setOf(Default)))
                val remote = transport(token)
                val session = remote.call(ExecutionOperations.RemoteCreate, RemoteCreateParams(Default, PolicyCeiling(tolerance = "full"))).id
                remote.call(ExecutionOperations.RemoteSend, RemoteSendParams(SendParams(Default, session, "hold", submissionId = "active"), PolicyCeiling(tolerance = "full")))
                val input = SendParams(Default, session, "later", submissionId = "dropped")
                val dropped = scope.async { remote.call(ExecutionOperations.RemoteSend, RemoteSendParams(input, PolicyCeiling(tolerance = "full"))) }
                within { admitted.await() }
                dropped.cancelAndJoin()
                release.complete(Unit)
                // One below the limit: the dropped request may still hold its place.
                val retries = coroutineScope { List(7) { async { remote.call(ExecutionOperations.RemoteSend, RemoteSendParams(input, PolicyCeiling(tolerance = "full"))) } }.awaitAll() }
                assertEquals(1, retries.distinct().size)
                assertTrue(retries.first().queued)
                val view = RawStream(scope, http, url, token, emptyList(), views = remoteView(session))
                view.opened()
                val snapshot = ProtocolJson.decodeFromJsonElement(SessionSnapshot.serializer(), ProtocolJson.decodeFromString(ViewEvent.serializer(), view.next(StreamEvents.Snapshot).data).payload)
                assertEquals(listOf("dropped"), snapshot.state.queued.map { it.id })
                view.job.cancelAndJoin()
                assertCode(WireErrorCode.Conflict) { remote.call(ExecutionOperations.RemoteSend, RemoteSendParams(input.copy(text = "changed"), PolicyCeiling(tolerance = "full"))) }
            } finally { release.complete(Unit); hold.complete(Unit) }
        }
    }

    test("sensitive interrupt previews stay redacted in initial snapshots and buffered replay") {
        gateway {
            val token = server.runtime.remoteLinks.grant(ExposureGrant("friend", setOf(Default)))
            val session = transport(token).call(ExecutionOperations.RemoteCreate, RemoteCreateParams(Default, PolicyCeiling(tolerance = "full"))).id
            val log = server.harness.log
            val pending = PendingInteraction.Approval(InteractionId("approval"), ToolCallId("call"), ToolNames.AGENTS_WAIT, "{}",
                preview = ChangePreview("Child result", body = "sensitive child content"))
            log.publish(Default, session, AgentEvent.QueueChanged(listOf(QueuedMessage("queued", "later"))))
            log.publish(Default, session, AgentEvent.RunStarted(RunId("run")))
            log.publish(Default, session, AgentEvent.InteractionRequested(pending))
            val first = RawStream(scope, http, url, token, emptyList(), views = remoteView(session))
            first.opened()
            val initial = first.next(StreamEvents.Snapshot)
            assertFalse(initial.data.contains("sensitive child content"))
            val snapshot = ProtocolJson.decodeFromJsonElement(SessionSnapshot.serializer(), ProtocolJson.decodeFromString(ViewEvent.serializer(), initial.data).payload)
            assertEquals("queued", snapshot.state.queued.single().id)
            assertNull(assertIs<PendingInteraction.Approval>(snapshot.state.pending.single()).preview!!.body)
            assertTrue(snapshot.run.isNotEmpty())
            first.job.cancelAndJoin()
            log.publish(Default, session, AgentEvent.InteractionResolved(pending.id))
            log.publish(Default, session, AgentEvent.InteractionRequested(pending.copy(id = InteractionId("second"))))
            log.publish(Default, session, AgentEvent.QueueChanged(emptyList()))
            val resumed = RawStream(scope, http, url, token, emptyList(), last = initial.id, views = remoteView(session))
            assertTrue(resumed.opened().resumed)
            within {
                while (true) {
                    val frame = resumed.next(StreamEvents.Delta)
                    assertFalse(frame.data.contains("sensitive child content"))
                    val delta = ProtocolJson.decodeFromJsonElement(RemoteSessionDelta.serializer(), ProtocolJson.decodeFromString(ViewEvent.serializer(), frame.data).payload)
                    val item = delta.change as? SessionChange.Item
                    if (item?.event is AgentEvent.QueueChanged) break
                }
            }
            server.runtime.remoteLinks.revoke("friend")
            resumed.next(StreamEvents.Closed)
            resumed.job.cancelAndJoin()
        }
    }

    test("revocation while replay waits on resource authorization discards the remaining buffer") {
        val replaying = AtomicBoolean(false)
        val validations = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val detached = CompletableDeferred<Unit>()
        // A heartbeat write makes the Server see the first connection leave even if no delta write fails.
        gateway(StreamLimits(heartbeat = 100.milliseconds), runtime = { original -> object : OperationRuntime by original {
            override suspend fun authorizeView(operation: String, params: JsonElement, credential: Credential): Outcome<Unit> {
                if (replaying.get() && validations.incrementAndGet() == 3) { entered.complete(Unit); release.await() }
                return original.authorizeView(operation, params, credential)
            }
            override suspend fun attach(credential: Credential, stream: String): kinuvo.protocol.runtime.Attachment {
                val held = original.attach(credential, stream)
                return kinuvo.protocol.runtime.Attachment { held.detach(); detached.complete(Unit) }
            }
        } }) {
            val token = server.runtime.remoteLinks.grant(ExposureGrant("friend", setOf(Default)))
            val session = transport(token).call(ExecutionOperations.RemoteCreate, RemoteCreateParams(Default, PolicyCeiling(tolerance = "full"))).id
            val first = RawStream(scope, http, url, token, emptyList(), views = remoteView(session))
            first.opened()
            val snapshot = first.next(StreamEvents.Snapshot)
            first.job.cancelAndJoin()
            repeat(10) { server.harness.log.append(Default, session, SessionEntry.UserMessage("$it")) }
            // The first connection's writer takes authorizations until its writes fail and the Server sees it leave.
            within { detached.await() }
            replaying.set(true)
            val resumed = RawStream(scope, http, url, token, emptyList(), last = snapshot.id, views = remoteView(session))
            try {
                within { entered.await() }
                assertTrue(resumed.opened().resumed)
                server.runtime.remoteLinks.revoke("friend")
                // Authorization stays suspended until shutdown delivers its terminal frame.
                val terminal = within { resumed.received.receive() }
                assertEquals(StreamEvents.Closed, terminal.event)
                assertEquals(WireErrorCode.Unauthenticated, ProtocolJson.decodeFromString(WireError.serializer(), terminal.data).code)
                within { resumed.job.join() }
                assertTrue(resumed.received.tryReceive().isClosed)
            } finally { release.complete(Unit) }
        }
    }
}
