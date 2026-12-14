// Real threads: registering Surface catalogs and detaching race across threads in production.
@file:RealTime

package kinuvo.server

import arrow.core.raise.context.either
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.surface.SurfaceError
import kinuvo.protocol.surface.UiCatalog
import kinuvo.testing.RealTime
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Holds a registration inside [connect] until the test lets it go. */
private class PausedSurfaces : SurfaceCatalogs() {
    val entered = CountDownLatch(1)
    val proceed = CountDownLatch(1)
    override fun connect(connection: Any, catalogs: List<UiCatalog>) {
        entered.countDown()
        proceed.await()
        super.connect(connection, catalogs)
    }
}

val GatewayCatalogRaceTest by testSuite {
    test("a detach during a catalog registration waits for it, so no catalogs outlive their stream") {
        val surfaces = PausedSurfaces()
        val clients = GatewayClients(RecordingHost(surfaces = surfaces), this, { 0L }, ids())
        val attached = clients.attach(phone, "a")
        val registering = thread { either<SurfaceError, Unit> { clients.caller(phone, emptySet(), "a").setSurfaceCatalogs(listOf(UiCatalog("c1"))) } }
        surfaces.entered.await()
        val detaching = thread { runBlocking { attached.detach() } }
        // Unserialized, the detach finishes here and the registration then leaves an orphan; serialized, it waits on the lock.
        while (detaching.state != Thread.State.WAITING && detaching.state != Thread.State.TERMINATED) Thread.onSpinWait()
        surfaces.proceed.countDown()
        registering.join()
        detaching.join()
        assertTrue(surfaces.forRun().isEmpty(), "orphaned catalogs: ${surfaces.forRun()}")
        assertTrue(clients.connectedDevices().isEmpty())
    }
}
