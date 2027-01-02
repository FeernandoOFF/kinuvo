package kinuvo.server.storage

import kinuvo.protocol.routine.RoutineRef
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionSettings
import kinuvo.protocol.session.parseTaskPrompt

/** The Session facts a list shows, a pure fold of the log: [entries] counts every position, discarded or not. */
data class SessionProjection(
    val routine: RoutineRef? = null,
    val settings: SessionSettings = SessionSettings(),
    val title: String? = null,
    val task: String? = null,
    val answered: Boolean = false,
    val details: SessionEntry.Details = SessionEntry.Details(),
    val entries: Int = 0,
) {
    operator fun plus(e: SessionEntry): SessionProjection = when (e) {
        is SessionEntry.Outcome -> copy(answered = answered || e.report)
        is SessionEntry.Started -> copy(routine = e.routine)
        is SessionEntry.Settings -> copy(settings = e.settings)
        is SessionEntry.Details -> copy(details = e)
        is SessionEntry.UserMessage -> {
            val next = copy(answered = answered || e.routine == null)
            if (title != null) next else {
                val run = parseTaskPrompt(e.text)
                next.copy(task = run?.first, title = shortTitle(run?.second ?: e.text.ifBlank { e.attachments.firstOrNull()?.name.orEmpty() }))
            }
        }
        else -> this
    }.let { it.copy(entries = entries + 1) }

    companion object {
        fun of(entries: List<SessionEntry>) = entries.fold(SessionProjection()) { projection, entry -> projection + entry }
    }
}

private const val TITLE_CHARS = 60

/** [text] on one line, cut at a word to fit a list. */
internal fun shortTitle(text: String): String {
    val line = text.trim().replace(Whitespace, " ")
    if (line.length <= TITLE_CHARS) return line
    return line.take(TITLE_CHARS + 1).substringBeforeLast(' ', line.take(TITLE_CHARS)) + "…"
}

private val Whitespace = Regex("\\s+")
