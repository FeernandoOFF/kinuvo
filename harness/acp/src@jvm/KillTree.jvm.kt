package kinuvo.harness.acp

internal actual fun killTree(process: Process) {
    process.descendants().forEach { it.destroyForcibly() }
    process.destroyForcibly()
}
