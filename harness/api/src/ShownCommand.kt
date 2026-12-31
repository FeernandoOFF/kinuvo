package kinuvo.harness

private const val MAX_COMMAND = 8_000

/** A command as an Approval shows it: every line kept, other control characters as spaces, and any cut said so. */
fun shownCommand(command: String): String {
    val text = command.replace("\r\n", "\n").map { if (it.isISOControl() && it != '\n' && it != '\t') ' ' else it }.joinToString("")
    return if (text.length <= MAX_COMMAND) text else text.take(MAX_COMMAND) + "\n… ${text.length - MAX_COMMAND} more characters aren't shown"
}
