package kinuvo.protocol.device

import de.infix.testBalloon.framework.core.testSuite

import kotlin.test.assertEquals

val ArchTest by testSuite {
    test("architecture names have one mapping") {
        listOf("amd64", "x86_64", "AMD64", "X86_64").forEach { assertEquals(Arch.X64, Arch.fromName(it)) }
        listOf("aarch64", "arm64", "AARCH64", "ARM64").forEach { assertEquals(Arch.Arm64, Arch.fromName(it)) }
        listOf("", "x86", "arm", "riscv64").forEach { assertEquals(Arch.Unknown, Arch.fromName(it)) }
    }
}
