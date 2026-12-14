package kinuvo.cli

import kinuvo.sources.system
import com.github.ajalt.clikt.core.CliktError
import kinuvo.client.DirectTransport
import kinuvo.client.KinuvoClient
import java.io.File
import kinuvo.plugins.cua.DesktopComputer
import kinuvo.server.jvm.kinuvoHome
import kinuvo.server.jvm.JvmServerHost
import kinuvo.protocol.device.DeviceToolKind
import kotlinx.coroutines.withTimeout

/** Offers the CLI's desktop as a Device through the same protocol as the desktop app. */
internal class CliComputer(server: JvmServerHost, private val desktop: DesktopComputer = DesktopComputer(File(kinuvoHome().toString()), server.harness.sources.dispatchers.io)) : AutoCloseable {
    init {
        System.setProperty("java.awt.headless", "true")
        if (!desktop.ready) throw CliktError("Computer use needs an installed cua-driver or a supported desktop platform for automatic download.")
    }

    private val client = KinuvoClient("local://kinuvo", "Server desktop", transport = DirectTransport(server.runtime.operations, server.auth.sessionToken(), backgroundScoped = true, clock = server.harness.sources.clock),
        deviceTools = { setOf(DeviceToolKind.Computer) }, computer = desktop::perform)

    suspend fun connect() {
        client.setActive(false)
        withTimeout(10_000) { client.connect() }
    }

    override fun close() { client.close(); desktop.close() }
}
