package kinuvo.harness.builtin

import kotlinx.io.files.Path

actual fun localTracing(traces: Path): AgentTracing = object : AgentTracing {
    override fun close() {}
}
