package kinuvo.harness.acp

internal actual fun killTree(process: Process) {
    process.destroyForcibly()
}
