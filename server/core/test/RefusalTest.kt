package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Link
import kinuvo.protocol.operation.Capability.Management
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

val RefusalTest by testSuite {
    val device = setOf(Device)
    val manager = setOf(Device, Management)
    val link = setOf(Link)

    test("a caller holding every declared capability may call") {
        assertNull(refusal(device, "m", Requirement.all(setOf(Device))))
        assertNull(refusal(manager, "m", Requirement.all(setOf(Management))))
        assertNull(refusal(link, "m", Requirement.all(setOf(Link))))
        listOf(device, manager, link).forEach { assertNull(refusal(it, "m", Requirement.DeviceOrLink)) }
        assertFailsWith<IllegalArgumentException> { Requirement(listOf(emptySet())) }
    }

    test("a Device without management access is told so, even for unknown methods") {
        assertEquals(AccessError.ManagementRequired, refusal(device, "m", Requirement.all(setOf(Management))))
        assertEquals(AccessError.ManagementRequired, refusal(device, "nope", null))
        assertEquals(AccessError.UnknownMethod("m"), refusal(device, "m", Requirement.all(setOf(Link))))
    }

    test("a manager hears about unknown and link-only methods") {
        assertEquals(AccessError.UnknownMethod("nope"), refusal(manager, "nope", null))
        assertEquals(AccessError.UnknownMethod("m"), refusal(manager, "m", Requirement.all(setOf(Link))))
    }

    test("a link hears only that it is restricted") {
        assertEquals(AccessError.LinkRestricted, refusal(link, "m", Requirement.all(setOf(Device))))
        assertEquals(AccessError.LinkRestricted, refusal(link, "m", Requirement.all(setOf(Management))))
        assertEquals(AccessError.LinkRestricted, refusal(link, "nope", null))
    }
}
