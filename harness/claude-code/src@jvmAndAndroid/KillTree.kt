package kinuvo.harness.claudecode

/** Kills [process] and, where the platform can list them, its descendants, so none keeps a pipe open. */
internal expect fun killTree(process: Process)
