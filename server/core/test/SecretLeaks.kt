package kinuvo.server

import kotlin.test.assertEquals
import kotlin.test.assertFalse

internal const val SENTINEL = "sentinel-token-7f3a"

/** A failure shaped like a CLI that echoed a token, with it in the message, the cause and a suppressed exception. */
internal fun leakyFailure(argument: Boolean = false): Exception = if (argument) {
    IllegalArgumentException("Invalid environment variable value: $SENTINEL", IllegalArgumentException("cause $SENTINEL")).apply { addSuppressed(IllegalStateException("suppressed $SENTINEL")) }
} else {
    IllegalStateException("stderr: bad $SENTINEL", IllegalStateException("cause $SENTINEL")).apply { addSuppressed(IllegalStateException("suppressed $SENTINEL")) }
}

internal fun Throwable.assertNoSentinel() {
    generateSequence(this) { it.cause }.forEach { e ->
        assertFalse(SENTINEL in e.toString(), e.toString())
        e.suppressedExceptions.forEach { assertFalse(SENTINEL in it.toString()) }
    }
    assertEquals(null, cause)
}
