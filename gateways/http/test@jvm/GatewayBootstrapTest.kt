@file:RealTime

package kinuvo.gateways.http

import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.device.DeviceOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionListParams
import kinuvo.protocol.session.SubscribeParams
import kinuvo.protocol.runtime.ViewRequest
import kinuvo.protocol.runtime.ViewFailed
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.BootstrapResult
import kinuvo.protocol.connection.CatalogVersion
import kinuvo.protocol.connection.ConnectionDescription
import kinuvo.protocol.execution.ExposureGrant
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.Catalog
import kinuvo.protocol.runtime.Attachment
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.server.ConnectionSecurity
import kinuvo.sources.Sources
import kinuvo.sources.clockOf
import kinuvo.sources.system
import kinuvo.testing.RealTime
import kinuvo.testing.TEST_EPOCH_MILLIS
import kinuvo.testing.server.TestServer
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.datetime.TimeZone
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

private suspend fun Gateway.bootstrap(params: BootstrapParams, token: String? = null) = http.post("$url/auth/device") {
    token?.let(::bearerAuth)
    setBody(ProtocolJson.encodeToString(BootstrapParams.serializer(), params))
}

private suspend fun Gateway.catalog(token: String, major: Int = CatalogVersion.Current) = http.get("$url/catalog") {
    bearerAuth(token)
    header(CatalogVersion.Header, major)
}

private suspend fun Gateway.pair(name: String = "phone", zone: String? = null): BootstrapResult {
    val response = bootstrap(BootstrapParams(name, server.pairingCode, zone))
    assertEquals(HttpStatusCode.OK, response.status)
    return ProtocolJson.decodeFromString(BootstrapResult.serializer(), response.bodyAsText())
}

val GatewayBootstrapTest by testSuite(testConfig = TestConfig.testScope(false)) {
    for (linked in listOf(false, true)) test("${if (linked) "grant" else "Device"} revocation during stream opening closes immediately") {
        val opening = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()
        val detaching = CompletableDeferred<Unit>()
        val detached = CompletableDeferred<Unit>()
        gateway(runtime = { original ->
            object : OperationRuntime by original {
                override suspend fun attach(credential: Credential, stream: String): Attachment {
                    val attachment = original.attach(credential, stream)
                    return Attachment {
                        detaching.complete(Unit)
                        detached.await()
                        attachment.detach()
                    }
                }
                override suspend fun events(names: Set<String>, credential: Credential, stream: String) =
                    original.events(names, credential, stream).also {
                        opening.complete(stream)
                        release.await()
                    }
            }
        }) {
            val token = if (linked) server.runtime.remoteLinks.grant(ExposureGrant("friend", setOf(Default))) else server.pairDevice()
            val stream = stream(token, SessionOperations.SessionChanged.name)
            val id = within { opening.await() }
            try {
                if (linked) server.runtime.remoteLinks.revoke("friend") else server.auth.revoke(requireNotNull(server.auth.deviceOf(token)))
            } finally { release.complete(Unit) }
            try {
                assertEquals(WireErrorCode.Unauthenticated, ProtocolJson.decodeFromString(WireError.serializer(), stream.next(StreamEvents.Closed).data).code)
                within { detaching.await() }
                assertNotNull(gateway.streams[id], "closing streams retain their identity until attachment cleanup finishes")
            } finally { detached.complete(Unit) }
            within { stream.job.join() }
            assertNull(gateway.streams[id])
        }
    }

    test("grants receive no ordinary families or Management events and cannot open Device views or subscribe") {
        gateway {
            val manager = server.pairDevice("manager")
            val token = server.runtime.remoteLinks.grant(ExposureGrant("friend", setOf(Default)))
            val families = listOf(SessionOperations.SessionChanged.name, DeviceOperations.DevicesChanged.name, ExecutionOperations.ExecutionCatalogChanged.name, ScreenOperations.ScreensChanged.name)
            val grant = RawStream(scope, http, url, token, families, views = listOf(ViewRequest("chats", SessionOperations.Sessions.name,
                ProtocolJson.encodeToJsonElement(SessionListParams.serializer(), SessionListParams(Default)))))
            val opened = grant.opened()
            val failed = ProtocolJson.decodeFromString(ViewFailed.serializer(), grant.next(StreamEvents.ViewFailed).data)
            assertEquals(WireErrorCode.Forbidden, failed.error.code)
            val owner = stream(manager, *families.toTypedArray())
            owner.opened()
            val session = transport(manager).call(SessionOperations.Create, AgentRef(Default))
            assertEquals(WireErrorCode.Forbidden, post(SessionOperations.Subscribe, SubscribeParams(Default, session.id), token, opened.stream).let { it?.code })
            // A Device receives the same family the linked stream asked for.
            within { while (owner.event().name != SessionOperations.SessionChanged.name) Unit }
            server.runtime.remoteLinks.revoke("friend")
            within {
                var closed = false
                for (event in grant.received) {
                    assertTrue(event.event != StreamEvents.Event, "A linked caller received an ordinary event family")
                    if (event.event == StreamEvents.Closed) { closed = true; break }
                }
                assertTrue(closed)
            }
            grant.job.cancelAndJoin()
            owner.job.cancelAndJoin()
        }
    }

    test("pair once then reconnect as the same Device without opening a Frame channel") {
        gateway {
            val code = server.pairingCode
            val paired = pair()
            assertNotNull(paired.connection.deviceId)
            assertEquals(HttpStatusCode.Unauthorized, bootstrap(BootstrapParams("other", code)).status)
            val reconnected = bootstrap(BootstrapParams("phone"), paired.token)
            assertEquals(HttpStatusCode.OK, reconnected.status)
            val result = ProtocolJson.decodeFromString(BootstrapResult.serializer(), reconnected.bodyAsText())
            assertEquals(paired.token, result.token)
            assertEquals(paired.connection.deviceId, result.connection.deviceId)
            assertEquals(1, server.auth.paired(paired.token).size)
            assertTrue(server.spy.requests.isEmpty())
            assertTrue(server.auth.toolDevices().all { it.tools.isEmpty() })
        }
    }

    test("catalog covers connection metadata and separates catalog major from WebSocket version") {
        gateway {
            val paired = pair()
            val response = catalog(paired.token)
            assertEquals(HttpStatusCode.OK, response.status)
            val description = ProtocolJson.decodeFromString(ConnectionDescription.serializer(), response.bodyAsText())
            assertEquals(CatalogVersion.Current, description.catalogMajor)
            assertEquals(Catalog.descriptors, description.operations)
            assertEquals(Catalog.events.map { it.descriptor }, description.events)
            assertEquals(server.harness.serverId, description.serverId)
            assertEquals("Test Server", description.serverName)
            assertEquals(server.runtime.capabilities, description.capabilities)
            assertEquals(server.harness.usage.value, description.usage)
            assertTrue(description.management)
            assertEquals(paired.connection.deviceId, description.deviceId)
            assertEquals(HttpStatusCode.Conflict, catalog(paired.token, 9).status)
            val mismatch = bootstrap(BootstrapParams("phone", catalogMajor = 9), paired.token)
            assertEquals(HttpStatusCode.Conflict, mismatch.status)
            assertEquals(WireErrorCode.ProtocolMismatch, ProtocolJson.decodeFromString(WireError.serializer(), mismatch.bodyAsText()).code)
            assertEquals(HttpStatusCode.NotFound, http.post("$url/operations/future.operation") { bearerAuth(paired.token); setBody("{}") }.status)
        }
    }

    test("bootstrap validates shape and refuses invalid and revoked tokens") {
        gateway {
            assertEquals(HttpStatusCode.Unauthorized, bootstrap(BootstrapParams("phone"), "unknown").status)
            assertEquals(HttpStatusCode.Unauthorized, catalog("unknown").status)
            assertEquals(HttpStatusCode.BadRequest, bootstrap(BootstrapParams("phone")).status)
            val paired = pair()
            assertEquals(HttpStatusCode.BadRequest, bootstrap(BootstrapParams("phone", server.pairingCode), paired.token).status)
            server.auth.revoke(requireNotNull(paired.connection.deviceId))
            assertEquals(HttpStatusCode.Unauthorized, bootstrap(BootstrapParams("phone"), paired.token).status)
            assertEquals(HttpStatusCode.Unauthorized, catalog(paired.token).status)
        }
    }

    test("an expired Device credential cannot bootstrap or read the catalog") {
        val time = AtomicLong(TEST_EPOCH_MILLIS)
        gateway(start = { TestServer.start(sources = Sources.system().copy(clock = clockOf(time::get))) }) {
            val paired = pair()
            time.addAndGet(91.days.inWholeMilliseconds)
            assertEquals(HttpStatusCode.Unauthorized, bootstrap(BootstrapParams("phone"), paired.token).status)
            assertEquals(HttpStatusCode.Unauthorized, catalog(paired.token).status)
        }
    }

    test("only a Management bootstrap updates timezone and invalid zones leave it unchanged") {
        gateway {
            val manager = pair(zone = "Pacific/Auckland")
            assertEquals(TimeZone.of("Pacific/Auckland"), server.harness.timeZone)
            pair("other", "America/New_York")
            assertEquals(TimeZone.of("Pacific/Auckland"), server.harness.timeZone)
            bootstrap(BootstrapParams("phone", timeZone = "invalid-zone"), manager.token)
            assertEquals(TimeZone.of("Pacific/Auckland"), server.harness.timeZone)
        }
    }

    test("an ephemeral CLI credential gains a Device identity without persisting a pairing") {
        gateway {
            val token = server.auth.sessionToken()
            val response = bootstrap(BootstrapParams("cli"), token)
            assertEquals(HttpStatusCode.OK, response.status)
            val result = ProtocolJson.decodeFromString(BootstrapResult.serializer(), response.bodyAsText())
            assertNotNull(result.connection.deviceId)
            assertTrue(result.connection.management)
            assertTrue(server.auth.paired(token).isEmpty())
            assertEquals(result.connection.deviceId, ProtocolJson.decodeFromString(BootstrapResult.serializer(), bootstrap(BootstrapParams("cli"), token).bodyAsText()).connection.deviceId)
        }
    }

    test("Execution grants resolve as linked callers and close streams when revoked") {
        gateway {
            val token = server.runtime.remoteLinks.grant(ExposureGrant("friend", setOf(Default)))
            val response = bootstrap(BootstrapParams("linked server"), token)
            assertEquals(HttpStatusCode.OK, response.status)
            val description = ProtocolJson.decodeFromString(BootstrapResult.serializer(), response.bodyAsText()).connection
            assertEquals(setOf(Capability.Link), description.granted)
            assertNull(description.deviceId)
            assertTrue(!description.management)
            for (operation in listOf("device.tools", "agents.list", "agent.create")) {
                assertEquals(HttpStatusCode.Forbidden, http.post("$url/operations/$operation") { bearerAuth(token); setBody("{}") }.status)
            }
            assertEquals(HttpStatusCode.OK, http.post("$url/operations/execution.remote.call") { bearerAuth(token); setBody("""{"action":"list"}""") }.status)
            val stream = stream(token, "devices.changed")
            stream.opened()
            server.runtime.remoteLinks.revoke("friend")
            assertEquals(WireErrorCode.Unauthenticated, ProtocolJson.decodeFromString(WireError.serializer(), stream.next(StreamEvents.Closed).data).code)
            assertEquals(HttpStatusCode.Unauthorized, catalog(token).status)
            stream.job.cancelAndJoin()
        }
    }

    test("rotating an Execution grant closes its old stream and preserves ownership") {
        gateway {
            val grant = ExposureGrant("friend", setOf(Default))
            val token = server.runtime.remoteLinks.grant(grant)
            val stream = stream(token, SessionOperations.SessionChanged.name)
            stream.opened()
            val identity = server.runtime.remoteLinks.grant("friend")!!.identity
            val session = SessionId("owned")
            server.runtime.remoteLinks.claim(token, Default, session)
            val replacement = server.runtime.remoteLinks.rotate("friend")
            assertEquals(identity, server.runtime.remoteLinks.grant("friend")!!.identity)
            assertTrue(server.runtime.remoteLinks.owns(replacement, Default, session))
            assertEquals(WireErrorCode.Unauthenticated, ProtocolJson.decodeFromString(WireError.serializer(), stream.next(StreamEvents.Closed).data).code)
            assertEquals(HttpStatusCode.Unauthorized, catalog(token).status)
            assertEquals(HttpStatusCode.OK, catalog(replacement).status)
            stream.job.cancelAndJoin()
        }
    }

    test("an expired Execution grant closes its stream and cannot bootstrap or read the catalog") {
        val time = AtomicLong(TEST_EPOCH_MILLIS)
        gateway(start = { TestServer.start(sources = Sources.system().copy(clock = clockOf(time::get)), security = ConnectionSecurity(validationIntervalMillis = 100)) }) {
            val token = server.runtime.remoteLinks.grant(ExposureGrant("friend", setOf(Default), time.get() + 1_000))
            val stream = stream(token, SessionOperations.SessionChanged.name)
            stream.opened()
            time.addAndGet(1_000)
            assertEquals(WireErrorCode.Unauthenticated, ProtocolJson.decodeFromString(WireError.serializer(), stream.next(StreamEvents.Closed).data).code)
            assertEquals(HttpStatusCode.Unauthorized, bootstrap(BootstrapParams("linked"), token).status)
            assertEquals(HttpStatusCode.Unauthorized, catalog(token).status)
            stream.job.cancelAndJoin()
        }
    }

}
