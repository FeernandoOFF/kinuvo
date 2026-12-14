package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val DigestTest by testSuite {
    test("request fingerprints are SHA-256 on every platform") {
        val vectors = listOf(
            "" to "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            "abc" to "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            "a".repeat(1_000_000) to "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
        )
        for ((body, expected) in vectors) {
            assertEquals(expected, KeyedRetries.fingerprint(body.encodeToByteArray()).toHexString())
        }
    }
}
