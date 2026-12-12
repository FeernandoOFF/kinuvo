package kinuvo.plugins.apple

import kinuvo.testing.fixedSources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.TaskAccessDenied
import kinuvo.server.plugin.TaskChange
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class AppleRemindersTestFixture {
    val system = FakeAppleSystem()
    val reminders = AppleReminders(Apple(system, fixedSources().dispatchers.io))
}

val AppleRemindersTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AppleRemindersTestFixture() } asContextForEach {
        test("maps lists and tasks", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertEquals(listOf("Errands", "Work"), reminders.lists().map { it.name })
                    val open = reminders.tasks("errands")
                    assertEquals(listOf("Buy milk", "Call mum"), open.map { it.title })
                    assertEquals(LocalDate(2026, 11, 13), open.last().due)
                    assertEquals("About the trip", open.last().notes)
                    assertEquals(listOf("File report"), reminders.tasks("work", includeDone = true).map { it.title })
                    assertEquals("work", system.calls.last { it.first == "reminders.list" }.second["list"]!!.jsonPrimitive.content)
                }
            }
        }

        test("finds a task or null", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertEquals("Buy milk", reminders.task("r1")!!.title)
                    assertNull(reminders.task("gone"))
                }
            }
        }

        test("creates and updates", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val created = reminders.create("work", "Pay rent", "Before Friday", LocalDate(2026, 11, 20))
                    assertEquals("work", created.listId)
                    assertEquals(LocalDate(2026, 11, 20), created.due)
                    val sent = system.calls.last { it.first == "reminders.create" }.second
                    assertEquals("2026-11-20", sent["due"]!!.jsonPrimitive.content)

                    val done = reminders.update("r1", TaskChange(done = true, clearDue = true, notes = "Oat"))
                    assertTrue(done.done)
                    assertNull(done.due)
                    assertEquals("Oat", done.notes)
                    assertFalse(reminders.update("r1", TaskChange(done = false)).done)
                }
            }
        }

        test("authorize reports what to do when denied", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    reminders.authorize()
                    system.access = "denied"
                    assertEquals("Enable Kinuvo in System Settings.", assertFailsWith<TaskAccessDenied> { reminders.authorize() }.message)
                    assertEquals("denied", assertFailsWith<AppleException> { reminders.lists() }.code)
                }
            }
        }

        test("exposes permission state", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertEquals(mapOf("reminders" to "fullAccess", "calendar" to "fullAccess"), Apple(system, fixedSources().dispatchers.io).status())
                    assertEquals("fullAccess", Apple(system, fixedSources().dispatchers.io).authorize("calendar").status)
                    system.access = "denied"
                    assertEquals("denied", Apple(system, fixedSources().dispatchers.io).authorize("calendar").status)
                }
            }
        }

        test("an unavailable system says so", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val error = assertFailsWith<AppleException> { AppleReminders(Apple(UnavailableAppleSystem(), fixedSources().dispatchers.io)).lists() }
                    assertEquals("unavailable", error.code)
                    assertEquals(UNAVAILABLE, error.message)
                    assertTrue("Kinuvo desktop app" in UNAVAILABLE && "iPhone app" in UNAVAILABLE)
                }
            }
        }
    }
}
