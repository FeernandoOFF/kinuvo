package kinuvo.harness.acp

/** Kills [process] and, where the platform can list them, its descendants, so none keeps its output pipe open. */
internal expect fun killTree(process: Process)
