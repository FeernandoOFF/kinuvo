package kinuvo.harness.builtin

import kotlinx.coroutines.CancellationException

/** Where the built-in loop records spans. Attributes carry names, ids and counts only, never payloads. */
interface RunTrace : AutoCloseable {
    fun start(name: String, parent: TraceSpan?, attributes: Map<String, Any>): TraceSpan
    override fun close() {}

    companion object {
        val None: RunTrace = object : RunTrace {
            override fun start(name: String, parent: TraceSpan?, attributes: Map<String, Any>) = TraceSpan.None
        }
    }
}

interface TraceSpan {
    fun set(key: String, value: Any)
    /** Ends the span, failed with [error] as its type when given. */
    fun end(error: String? = null)

    companion object {
        val None: TraceSpan = object : TraceSpan {
            override fun set(key: String, value: Any) {}
            override fun end(error: String?) {}
        }
    }
}

/** Runs [block] in a span that fails when [block] throws, is cancelled, or [failure] names an error in its result. */
internal suspend fun <T> RunTrace.span(name: String, parent: TraceSpan?, attributes: Map<String, Any>, failure: (T) -> String? = { null }, block: suspend (TraceSpan) -> T): T {
    val span = start(name, parent, attributes)
    var error: String? = "cancelled"
    try {
        return block(span).also { error = failure(it) }
    } catch (e: Throwable) {
        error = if (e is CancellationException) "cancelled" else e::class.simpleName ?: "error"
        throw e
    } finally {
        span.end(error)
    }
}
