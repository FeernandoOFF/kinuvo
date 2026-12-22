package kinuvo.harness.codex

internal actual fun killTree(process: Process) {
    process.destroyForcibly()
}
