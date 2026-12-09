package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.surface.UiCatalog
import kotlin.test.*

val SurfaceCatalogsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("requesting connection never borrows another devices catalogs") {
        val catalogs = SurfaceCatalogs()
        val rendered = listOf(UiCatalog("basic"))
        catalogs.connect("app", rendered)
        catalogs.connect("cli", emptyList())
        assertEquals(rendered, catalogs.forRun("app"))
        assertEquals(emptyList(), catalogs.forRun("cli"))
        assertEquals(rendered, catalogs.forRun())
        catalogs.disconnect("app")
        assertEquals(emptyList(), catalogs.forRun())
        assertEquals(emptyList(), catalogs.forRun("app"))
    }

    test("unattached runs use most recently connected active advertiser") {
        val catalogs = SurfaceCatalogs()
        val first = listOf(UiCatalog("first"))
        val second = listOf(UiCatalog("second"))
        catalogs.connect("first", first)
        catalogs.connect("second", second)
        catalogs.connect("cli", emptyList())
        assertEquals(second, catalogs.forRun())
        catalogs.disconnect("second")
        assertEquals(first, catalogs.forRun())
        catalogs.disconnect("first")
        assertEquals(emptyList(), catalogs.forRun())
    }
}
