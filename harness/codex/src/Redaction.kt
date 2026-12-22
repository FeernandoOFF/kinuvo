package kinuvo.harness.codex

private const val REDACTED = "[redacted]"

private val Rules: List<Pair<Regex, (MatchResult) -> String>> = listOf(
    Regex("""(?i)("?(?:authorization|access_token|refresh_token|id_token|api_key|apikey|openai_api_key|secret|password|token|account_id)"?\s*[:=]\s*)("[^"]*"|(?:bearer\s+)?[^\s,;"']+)""") to { it.groupValues[1] + REDACTED },
    Regex("""(?i)\bbearer\s+[A-Za-z0-9._~+/=-]+""") to { "Bearer $REDACTED" },
    Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]*""") to { REDACTED },
    Regex("""\bsk-[A-Za-z0-9_-]{8,}""") to { REDACTED },
    Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+\.[A-Za-z0-9.-]+""") to { REDACTED },
    Regex("""(?:/Users|/home)/[^/\s"']+|[A-Za-z]:\\Users\\[^\\\s"']+""") to { "~" },
)

/** Process output shown or logged: tokens, keys, authorization values, email addresses and home directories removed. */
fun redactSecrets(text: String): String = Rules.fold(text) { current, (pattern, replacement) -> pattern.replace(current, replacement) }
