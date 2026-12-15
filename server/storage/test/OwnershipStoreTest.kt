package kinuvo.server.storage

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.push.PushSubscription
import kotlinx.coroutines.test.TestScope
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun device(id: String, hash: String, capabilities: Set<Capability> = setOf(Capability.Device), expiresAt: Long = 1_000, push: PushSubscription? = null) =
    NewDevice(id, "phone $id", pairedAt = 10, lastSeen = 10, tools = emptySet(), expiresAt = expiresAt, push = push, tailcatPhone = null, tokenId = "token-$id", tokenSha256 = hash, capabilities = capabilities)

private fun subscription(endpoint: String) = PushSubscription(endpoint, "key", "auth", urgent = true, activity = true)

val OwnershipStoreTest by testSuite(testConfig = TestConfig.testScope(true)) {
    suspend fun TestScope.store(block: suspend (OwnershipStore) -> Unit) = inMemoryDatabase().use { block(it.ownership) }

    test("pairing creates the one Owner and puts the Device under it") {
        testScope.store { store ->
            store.pair(1, device("a", "hash-a"))
            store.pair(2, device("b", "hash-b"))
            val snapshot = store.snapshot()
            val owner = snapshot.users.single()
            assertEquals(Role.Owner, owner.role)
            assertEquals(1, owner.createdAt)
            assertEquals(listOf(owner.id, owner.id), snapshot.devices.map { it.userId })
            assertEquals(owner.id, store.owner(99).id)
            assertEquals(1, store.snapshot().users.size)
        }
    }

    test("a token resolves while it is active, then not once expired") {
        testScope.store { store ->
            store.pair(1, device("a", "hash-a", expiresAt = 100))
            val snapshot = store.snapshot()
            assertEquals("a", snapshot.resolve("hash-a", now = 99)?.device?.id)
            assertNull(snapshot.resolve("hash-a", now = 100))
            assertNull(snapshot.resolve("unknown", now = 1))
        }
    }

    test("capability sets are kept per token") {
        testScope.store { store ->
            store.pair(1, device("plain", "hash-plain", setOf(Capability.Device)))
            store.pair(1, device("manager", "hash-manager", setOf(Capability.Device, Capability.Management)))
            val snapshot = store.snapshot()
            assertEquals(setOf(Capability.Device), snapshot.resolve("hash-plain", 1)?.token?.capabilities)
            assertEquals(setOf(Capability.Device, Capability.Management), snapshot.resolve("hash-manager", 1)?.token?.capabilities)
        }
    }

    test("rotation invalidates the old token, keeps identity and capabilities, and keeps one revoked record") {
        testScope.store { store ->
            store.pair(1, device("a", "hash-1", setOf(Capability.Device, Capability.Management), expiresAt = 100))
            store.rotate("a", at = 20, tokenId = "token-2", tokenSha256 = "hash-2", expiresAt = 500)
            var snapshot = store.snapshot()
            assertNull(snapshot.resolve("hash-1", 21))
            val access = assertNotNull(snapshot.resolve("hash-2", 21))
            assertEquals("a", access.device.id)
            assertEquals(500, access.device.expiresAt)
            assertEquals(setOf(Capability.Device, Capability.Management), access.token.capabilities)
            assertEquals(20, snapshot.tokens.single { it.tokenSha256 == "hash-1" }.revokedAt)

            store.rotate("a", at = 30, tokenId = "token-3", tokenSha256 = "hash-3", expiresAt = 600)
            snapshot = store.snapshot()
            assertEquals(setOf("hash-2", "hash-3"), snapshot.tokens.map { it.tokenSha256 }.toSet())
            assertNull(snapshot.resolve("hash-2", 31))
            assertNotNull(snapshot.resolve("hash-3", 31))
        }
    }

    test("revoking removes the Device and its tokens, and says whether it existed") {
        testScope.store { store ->
            store.pair(1, device("a", "hash-a"))
            store.pair(1, device("b", "hash-b"))
            assertTrue(store.revoke("a"))
            assertFalse(store.revoke("a"))
            val snapshot = store.snapshot()
            assertEquals(listOf("b"), snapshot.devices.map { it.id })
            assertEquals(listOf("hash-b"), snapshot.tokens.map { it.tokenSha256 })
            assertNull(snapshot.resolve("hash-a", 1))
        }
    }

    test("only the token's SHA-256 is stored") {
        testScope.inMemoryDatabase().use { database ->
            val raw = "raw-secret-token"
            database.ownership.pair(1, device("a", "hash-of-secret"))
            val rows = database.room.tokens().all()
            assertEquals("hash-of-secret", rows.single().tokenSha256)
            assertFalse(rows.single().toString().contains(raw))
            assertTrue(database.ownership.snapshot().tokens.none { it.tokenSha256 == raw })
        }
    }

    test("last seen, tools and push are set per Device, and one Device holds an endpoint") {
        testScope.store { store ->
            store.pair(1, device("a", "hash-a"))
            store.pair(1, device("b", "hash-b"))
            store.touch("a", 77)
            store.setTools("a", setOf(DeviceToolKind.Sleep, DeviceToolKind.Contacts))
            store.setPush("a", subscription("https://relay.test/x"))
            store.setPush("b", subscription("https://relay.test/x"))
            var snapshot = store.snapshot()
            assertEquals(77, snapshot.device("a")?.lastSeen)
            assertEquals(setOf(DeviceToolKind.Sleep, DeviceToolKind.Contacts), snapshot.device("a")?.tools)
            assertNull(snapshot.device("a")?.push)
            assertEquals("https://relay.test/x", snapshot.device("b")?.push?.endpoint)
            store.dropPush("https://relay.test/x")
            snapshot = store.snapshot()
            assertTrue(snapshot.devices.all { it.push == null })
        }
    }

    test("an import writes the Owner, its Devices and the receipt once") {
        testScope.store { store ->
            assertFalse(store.imported())
            assertEquals(2, store.import(5, listOf(device("a", "hash-a"), device("b", "hash-b", setOf(Capability.Device, Capability.Management)))))
            assertTrue(store.imported())
            assertNull(store.import(6, listOf(device("c", "hash-c"))))
            val snapshot = store.snapshot()
            assertEquals(listOf("a", "b"), snapshot.devices.map { it.id })
            assertEquals(1, snapshot.users.size)
            assertEquals(5, snapshot.users.single().createdAt)
        }
    }

    test("an import that fails writes nothing, receipt included") {
        testScope.store { store ->
            val failed = runCatching { store.import(5, listOf(device("a", "same"), device("b", "same"))) }
            assertTrue(failed.isFailure)
            assertFalse(store.imported())
            assertTrue(store.snapshot().devices.isEmpty())
            assertTrue(store.snapshot().users.isEmpty())
        }
    }
}
