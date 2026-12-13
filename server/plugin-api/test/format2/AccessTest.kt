package kinuvo.server.plugin.format2

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.plugin.PluginAccess
import kinuvo.protocol.plugin.PluginFileAccess.Read
import kinuvo.protocol.plugin.PluginFileAccess.ReadWrite
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.service.ServiceKind
import kinuvo.server.plugin.PluginGrants
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val AccessTest by testSuite {
    val instance = PluginInstanceId("test.access")
    val requested = PluginAccess(setOf("api", "files"), mapOf("notes" to ReadWrite, "cache" to ReadWrite), setOf("key", "token"))

    test("effective access is requested, approved and host policy together") {
        val approved = PluginAccess(setOf("api", "other"), mapOf("notes" to Read, "cache" to ReadWrite), setOf("key", "token"))
        val policy = PluginPolicy { _, access -> PluginAccess(access.network, access.files, access.secrets - "token") }
        assertEquals(PluginAccess(setOf("api"), mapOf("notes" to Read, "cache" to ReadWrite), setOf("key")), effectiveAccess(instance, requested, approved, policy))
        assertEquals(PluginAccess(), effectiveAccess(instance, requested, PluginAccess(), PluginPolicy.Unrestricted))
    }

    test("containment and grants within access") {
        assertTrue(PluginAccess(setOf("api"), mapOf("notes" to Read)) in requested)
        assertFalse(PluginAccess(setOf("elsewhere")) in requested)
        assertFalse(PluginAccess(files = mapOf("notes" to ReadWrite)) in PluginAccess(files = mapOf("notes" to Read)))
        val grants = PluginGrants(instance, mapOf("api" to "https://a", "files" to "https://f"), secrets = mapOf("key" to "k", "token" to "t"))
        assertEquals(PluginGrants(instance, mapOf("api" to "https://a"), secrets = mapOf("key" to "k")), grants.within(PluginAccess(setOf("api"), secrets = setOf("key"))))
    }
}

val ServiceIdTest by testSuite {
    test("service IDs reserve the separator of installation instances") {
        assertFailsWith<IllegalArgumentException> { Contribution.Service(ServiceKind.Search, "a/b") }
    }
}
