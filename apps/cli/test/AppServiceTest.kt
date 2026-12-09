package kinuvo.cli

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.jvm.LoginServiceSettings
import kinuvo.testing.harness.TemporaryDirectories
import com.github.ajalt.clikt.core.CliktError
import java.io.File
import kotlinx.serialization.json.Json
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class AppServiceTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val home = temporaryDirectories.create("app-service").toFile()
    val calls = mutableListOf<List<String>>()
    var status = "notRegistered"
    val spec = ServiceSpec("", "", "0.0.0.0", 8788, "${home.path}/.kinuvo/logs/server.log", mapOf("KINUVO_PUBLIC_URL" to "https://kinuvo.example.com"))

    fun app(agent: Boolean = true) = File(home, "Applications/Kinuvo.app").also { app ->
        File(app, AppService.EXECUTABLE).apply { parentFile.mkdirs(); writeText("#!/bin/sh"); setExecutable(true) }
        if (agent) File(app, AppService.AGENT).apply { parentFile.mkdirs(); writeText("<plist/>") }
    }

    fun service() = AppService(app(), home) { command ->
        calls += command
        when (command.first()) {
            "id" -> Sh(0, "501\n")
            "launchctl" -> Sh(1, "")
            else -> when (command.last()) {
                "status" -> Sh(0, "$status\n")
                "register" -> Sh(0, "").also { status = "enabled" }
                else -> Sh(0, "").also { status = "notRegistered" }
            }
        }
    }
}

val AppServiceTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AppServiceTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("tailcat persists for both service modes") {
            with(it) {
                val enabled = spec.copy(tailcat = true)
                assertContains(enabled.command, "--tailcat")
                val settings = Json.decodeFromString<LoginServiceSettings>(service().render(enabled))
                assertTrue(settings.options.tailcat)
            }
        }

        test("records the service settings for the app") {
            with(it) {
                val rendered = service().render(spec)
                assertContains(rendered, "\"home\":\"${home.path}/.kinuvo\"")
                assertContains(rendered, "\"port\":8788")
                assertContains(rendered, "\"host\":\"0.0.0.0\"")
                assertContains(rendered, "\"publicUrl\":\"https://kinuvo.example.com\"")
            }
        }

        test("install registers the bundled agent and uninstall removes it") {
            with(it) {
                val service = service()
                service.install(spec)
                assertEquals(spec.home, LoginServiceSettings.read(home.path)?.home)
                assertEquals(8788, LoginServiceSettings.read(home.path)?.options?.port)
                assertEquals(listOf(File(home, "Applications/Kinuvo.app/${AppService.EXECUTABLE}").path, "--service", "register"), calls.single())
                assertTrue(service.installed())

                service.uninstall()
                assertFalse(service.installed())
                assertNull(LoginServiceSettings.read(home.path))
            }
        }

        test("install removes an old style agent first") {
            with(it) {
                val old = Launchd(home)
                old.file.apply { parentFile.mkdirs(); writeText("<plist/>") }
                status = "enabled"
                val service = service()
                assertFalse(service.installed())
                service.install(spec)
                assertFalse(old.file.exists())
                assertTrue(calls.any { it.take(2) == listOf("launchctl", "bootout") })
                assertTrue(service.installed())
            }
        }

        test("waits for approval instead of reporting a running server") {
            with(it) {
                status = "requiresApproval"
                val service = service()
                assertTrue(service.installed())
                assertEquals("waiting for your approval", service.state())
                assertContains(service.bootHint().orEmpty(), "Login Items")
                assertEquals(1, calls.size)
                status = "notRegistered"
                val removed = service()
                assertFalse(removed.installed())
                assertEquals("not installed", removed.state())
            }
        }

        test("reports a failed unregister") {
            with(it) {
                val failing = AppService(app(), home) { Sh(1, "Operation not permitted\n") }
                assertEquals("Operation not permitted", assertFailsWith<CliktError> { failing.uninstall() }.message)
            }
        }

        test("finds only an app that bundles the agent") {
            with(it) {
                val system = File(home, "system")
                val unknown = { _: List<String> -> Sh(1, "") }
                assertNull(DesktopApp.find(home, system, unknown))
                app(agent = false)
                assertNull(DesktopApp.find(home, system, unknown))
                val installed = app()
                assertEquals(installed, DesktopApp.find(home, system, unknown))

                val elsewhere = File(home, "elsewhere/Kinuvo.app")
                elsewhere.parentFile.mkdirs()
                installed.renameTo(elsewhere)
                assertNull(DesktopApp.find(home, system, unknown))
                assertEquals(elsewhere, DesktopApp.find(home, system) { Sh(0, "${elsewhere.path}\n") })
            }
        }
    }
}
