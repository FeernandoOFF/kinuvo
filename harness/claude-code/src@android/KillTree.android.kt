package kinuvo.harness.claudecode

internal actual fun killTree(process: Process) {
    process.destroyForcibly()
}
