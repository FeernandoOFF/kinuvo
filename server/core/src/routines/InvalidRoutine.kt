package kinuvo.server.routines

/** A Routine or schedule the caller wrote wrongly. Saved data that fails to decode is not one. */
class InvalidRoutine(message: String) : IllegalArgumentException(message)

internal inline fun demand(condition: Boolean, message: () -> String) {
    if (!condition) throw InvalidRoutine(message())
}

internal inline fun <T : Any> demandNotNull(value: T?, message: () -> String): T = value ?: throw InvalidRoutine(message())
