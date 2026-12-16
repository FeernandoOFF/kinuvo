package kinuvo.server.plugin

import kinuvo.protocol.approval.Risk

/**
 * A bash command split into its simple commands at `&& || ; | &` and newlines, with quotes resolved. Anything it
 * can't follow (command substitution, subshells, heredocs, control flow, `eval`) leaves it [unparseable], which is
 * High risk and never trusted.
 */
class ShellCommand private constructor(val text: String, val parts: List<Part>, val unparseable: String?) {
    /**
     * One simple command: its [words] without leading `VAR=` [assignments], and where it redirects output to.
     * [expanded] when any word cannot be resolved to a literal without executing the shell.
     */
    data class Part(
        val words: List<String>,
        val assignments: Boolean = false,
        val outputs: List<String> = emptyList(),
        val inputs: List<String> = emptyList(),
        val expanded: Boolean = false,
    )

    /** The command's risk and what Trust rules would match, given the Agent's workspace [roots]. */
    fun assess(roots: List<String>): Assessment {
        if (unparseable != null) return Assessment(listOf(Action(Risk.High, listOf(text), "Can't be checked: $unparseable", trustable = false, checked = false)))
        if (parts.isEmpty()) return Assessment(listOf(Action(Risk.Low, emptyList())))
        return Assessment(parts.map { ShellRisk.classify(it, roots) })
    }

    /** Why a built-in rule refuses the command outright, e.g. deleting the home folder. */
    fun blocked(): String? {
        val lines = listOf(text) + parts.map { (it.words + it.outputs.flatMap { o -> listOf(">", o) }).joinToString(" ") }
        return BLOCKED.firstOrNull { (re, _) -> lines.any(re::containsMatchIn) }?.second
    }

    /**
     * Whether a Deny rule glob matches one of the commands, with or without wrappers like `env`, by its program's name
     * rather than path and, for git, without its global options; or the whole line.
     */
    fun matches(glob: String): Boolean {
        val re = globRegex(glob)
        if (re.matches(text.trim())) return true
        if (unparseable != null) return Regex("""(^|[\s;&|(`{])""" + re.pattern).containsMatchIn(text)
        val normalized = globRegex(ShellRisk.normalize(glob.trim().split(' ', limit = 2)).joinToString(" "))
        return parts.any { p ->
            (listOf(p.words) + ShellRisk.commands(p.words).flatMap { listOfNotNull(it, ShellRisk.canonical(it)) })
                .any { words -> words.joinToString(" ").let { re.matches(it) || normalized.matches(it) } }
        }
    }

    companion object {
        private val BLOCKED = listOf(
            Regex("""\brm\s+(-\S+\s+)*(/|/\*|~/?|~/\*|\${'$'}HOME/?|\${'$'}\{HOME\}/?)(\s|$|[;&|])""") to "deletes the root or home folder",
            Regex(""":\(\)\s*\{.*:\s*\|\s*:.*\}""") to "is a fork bomb",
            Regex("""\bmkfs(\.\w+)?\b""") to "formats a disk",
            Regex("""\bdd\b.*\bof=/dev/""") to "writes to a device",
            Regex(""">\s*/dev/(sd|disk|nvme|hd)""") to "writes to a device",
            Regex("""\b(curl|wget)\b[^|;&]*\|\s*(sudo\s+)?(ba|z|da)?sh\b""") to "runs a downloaded script",
        )

        fun globRegex(glob: String) = Regex(glob.trim().split('*').joinToString(".*") { seg -> seg.split('?').joinToString(".") { Regex.escape(it) } })

        /** [words] as one line that [words] reads back the same, quoting where needed. */
        fun quote(words: List<String>) = words.joinToString(" ") { w ->
            if (w.isNotEmpty() && w.all { it.isLetterOrDigit() || it in "_./=:@%+,-" }) w else "'" + w.replace("'", "'\\''") + "'"
        }

        /** The words of a saved Trust rule. */
        fun words(rule: String): List<String> =
            parse(rule).takeIf { it.unparseable == null }?.parts?.singleOrNull()?.words?.let(ShellRisk::normalize) ?: rule.split(' ').filter(String::isNotEmpty)

        fun parse(command: String): ShellCommand {
            if ("\\\n" in command) return ShellCommand(command, emptyList(), "backslash-newline")
            val parts = mutableListOf<Part>()
            var words = mutableListOf<String>()
            var outputs = mutableListOf<String>()
            var inputs = mutableListOf<String>()
            var unresolved = false
            val word = StringBuilder()
            var inWord = false
            var expanded = false
            var redirect: String? = null
            var i = 0
            fun fail(why: String) = ShellCommand(command, emptyList(), why)

            fun endWord() {
                if (!inWord) return
                val w = word.toString()
                unresolved = unresolved || expanded
                when (redirect) {
                    null -> words += w
                    ">" -> if (!(w.startsWith("&") && w.drop(1).let { it == "-" || it.all(Char::isDigit) })) outputs += w.removePrefix("&")
                    "<" -> if (!w.startsWith("&")) inputs += w
                }
                redirect = null
                word.clear()
                inWord = false
                expanded = false
            }
            fun endPart() {
                endWord()
                val assignments = words.takeWhile { ASSIGNMENT.matches(it) }
                val rest = words.drop(assignments.size)
                if (rest.isNotEmpty() || assignments.isNotEmpty() || outputs.isNotEmpty() || inputs.isNotEmpty()) {
                    parts += Part(rest, assignments.isNotEmpty(), outputs, inputs, unresolved)
                }
                words = mutableListOf(); outputs = mutableListOf(); inputs = mutableListOf()
                unresolved = false
            }
            /** Reads the `$` at [at] and returns the index of its last character. */
            fun dollar(at: Int): Int {
                inWord = true
                expanded = true
                val value = VARIABLE.matchAt(command, at)?.value ?: "$"
                word.append(value)
                return at + value.length - 1
            }

            while (i < command.length) {
                val c = command[i]
                val next = command.getOrNull(i + 1)
                when {
                    c == '\\' -> {
                        if (next == null) return fail("trailing escape")
                        word.append(next); inWord = true; i++
                    }
                    c == '\'' -> {
                        val end = command.indexOf('\'', i + 1).takeIf { it >= 0 } ?: return fail("unclosed quote")
                        word.append(command, i + 1, end); inWord = true; i = end
                    }
                    c == '"' -> {
                        inWord = true
                        i++
                        while (i < command.length && command[i] != '"') {
                            val d = command[i]
                            if (d == '`' || (d == '$' && command.getOrNull(i + 1) == '(')) return fail("command substitution")
                            when {
                                d == '\\' && command.getOrNull(i + 1) in setOf('"', '\\', '$', '`') -> { i++; word.append(command[i]) }
                                d == '$' -> i = dollar(i)
                                else -> word.append(d)
                            }
                            i++
                        }
                        if (i >= command.length) return fail("unclosed quote")
                    }
                    c == '`' || (c == '$' && next == '(') -> return fail("command substitution")
                    (c == '<' || c == '>') && next == '(' -> return fail("process substitution")
                    c == '<' && next == '<' -> return fail("heredoc")
                    c == '(' || c == ')' || c == '{' && (next == null || next.isWhitespace()) -> return fail("subshell or group")
                    c == '#' && !inWord -> while (i + 1 < command.length && command[i + 1] != '\n') i++
                    c == '$' -> i = dollar(i)
                    c == '>' || c == '<' || (c == '&' && next == '>') -> {
                        if (redirect != null && !inWord) return fail("redirect without a target")
                        if (inWord && word.all { it.isDigit() }) { word.clear(); inWord = false } else endWord()
                        if (c == '&') i++
                        redirect = if (c == '<' && command.getOrNull(i + 1) != '>') "<" else ">"
                        if (command.getOrNull(i + 1) == '>' || command.getOrNull(i + 1) == '|') i++
                        if (command.getOrNull(i + 1) == '&') { word.append('&'); inWord = true; i++ }
                    }
                    c == ';' || c == '\n' || c == '|' || c == '&' -> {
                        if (redirect != null && !inWord) return fail("redirect without a target")
                        endPart()
                        if ((c == '|' || c == '&') && (next == c || (c == '|' && next == '&'))) i++
                    }
                    c == ' ' || c == '\t' -> endWord()
                    c.isISOControl() -> return fail("control character")
                    else -> {
                        if (c in "*?[{}" || (c == '~' && (!inWord || word.lastOrNull() in setOf('=', ':')))) expanded = true
                        word.append(c); inWord = true
                    }
                }
                i++
            }
            if (redirect != null && !inWord) return fail("redirect without a target")
            endPart()
            parts.firstOrNull { it.words.firstOrNull() in KEYWORDS }?.let { return fail("shell control flow (${it.words.first()})") }
            parts.firstOrNull { it.words.firstOrNull() in EVAL }?.let { return fail("${it.words.first()} runs code it builds") }
            return ShellCommand(command, parts, null)
        }

        private val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*\\+?=.*", RegexOption.DOT_MATCHES_ALL)
        private val VARIABLE = Regex("""\$(?:([A-Za-z_][A-Za-z0-9_]*)|\{([^}]*)\}|[0-9@*#?$!-])""")
        internal val EVAL = setOf("eval", "source", ".")
        private val KEYWORDS = setOf("if", "then", "else", "elif", "fi", "for", "while", "until", "do", "done", "case", "esac", "select", "function", "coproc", "[[")
    }
}

/** Deterministic risk of one simple command: read-only programs with known flags are Low, destructive ones High. */
internal object ShellRisk {
    fun classify(part: ShellCommand.Part, roots: List<String>): Action {
        fun unchecked(reason: String) = Action(Risk.High, normalize(part.words), reason, trustable = false, checked = false)
        if (part.expanded || part.assignments) return unchecked("Words or environment can't be fully resolved")
        if (part.words.isEmpty()) return Action(Risk.Medium, emptyList(), "Only redirects files", trustable = false)
        val words = unwrap(part.words) ?: return unchecked("Wrapper options can't be checked")
        val program = words.firstOrNull() ?: return Action(Risk.Medium, part.words, "Only redirects output", trustable = false)
        val name = program(program)
        fun untrusted(reason: String) = Action(Risk.High, words, reason, trustable = false, checked = false)
        if (name.isEmpty()) return untrusted("No literal program")
        if (name in OTHER_SHELLS) return untrusted("$name runs commands that can't be checked")
        execution(words, name)?.let { return untrusted(it) }
        if (name == "git" && gitSubcommand(words) == null) return untrusted("git's global options can change execution or can't be checked")
        if (name in SHELLS || name in INTERPRETERS) inline(words, name)?.let { return untrusted(it) }

        val wrapped = commands(part.words).dropLast(1).any { program(it.first()) in setOf("env", "nohup") }
        val writes = part.outputs.any { it != "/dev/null" }
        val outside = (words.drop(1) + part.inputs).any { outside(it, roots) }
        val floor = if (wrapped || writes || outside) Risk.Medium else Risk.Low
        high(words, name)?.let { return Action(Risk.High, words, it, exact = true, floor = floor) }
        val low = '/' !in program && low(words, name)
        val risk = if (low) floor else Risk.Medium
        val reason = when {
            risk == Risk.Low -> null
            !low -> if (name in KNOWN_CHANGES) "$name can change things" else "$name isn't known to be read-only"
            wrapped -> "Runs through a command wrapper"
            writes -> "Writes to ${part.outputs.first { it != "/dev/null" }}"
            else -> "Reads outside the workspace"
        }
        return Action(risk, words, reason, key = key(words), floor = floor)
    }

    /** What Trust rules are saved as: the program, plus the subcommand or script for tools that have them. */
    private fun key(words: List<String>): List<String> {
        val program = words.first()
        val name = program(program)
        if (name == "git") return listOfNotNull(program, gitSubcommand(words)?.first)
        val sub = words.drop(1).firstOrNull { !it.startsWith("-") }
        val keyed = name in SUBCOMMANDS || program.startsWith("./") || name in SHELLS || name in INTERPRETERS
        return if (sub != null && keyed) listOf(program, sub) else listOf(program)
    }

    fun path(value: String): String {
        val segments = mutableListOf<String>()
        for (segment in value.replace('\\', '/').split('/')) when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty() && segments.last() != "..") segments.removeAt(segments.lastIndex)
                else if (!value.startsWith('/')) segments += segment
            else -> segments += segment
        }
        val prefix = if (value.startsWith('/')) "/" else if (value.startsWith("./")) "./" else ""
        return (prefix + segments.joinToString("/")).ifEmpty { if (value.isEmpty()) "" else "." }
    }

    fun normalize(words: List<String>): List<String> = words.firstOrNull()?.let { first ->
        listOf(path(first).lowercase()) + words.drop(1)
    }.orEmpty()

    fun program(value: String): String = path(value).substringAfterLast('/').lowercase().removeSuffix(".exe").let { name ->
        VERSIONED.matchEntire(name)?.groupValues?.get(1) ?: name
    }

    /** [words] with the program by name and, for git, its subcommand right after it; null when git's options hide it. */
    fun canonical(words: List<String>): List<String>? {
        val name = program(words.firstOrNull() ?: return null)
        if (name != "git") return listOf(name) + words.drop(1)
        return gitSubcommand(words, allowConfig = true)?.let { (sub, rest) -> listOf("git", sub) + rest }
    }

    /** Every exactly extracted command, including intermediate wrappers. */
    fun commands(words: List<String>): List<List<String>> = buildList {
        var current = normalize(words)
        while (current.isNotEmpty()) {
            add(current)
            if (!wrapper(current)) break
            current = normalize(wrapped(current) ?: break)
        }
    }

    fun unwrap(words: List<String>): List<String>? = commands(words).lastOrNull()?.takeUnless(::wrapper)

    private fun wrapper(words: List<String>) = program(words.first()) in WRAPPERS &&
        !(program(words.first()) == "env" && words.size == 1)

    private fun wrapped(words: List<String>): List<String>? {
        val name = program(words.first())
        val args = words.drop(1)
        if (name == "command" && args.firstOrNull() in setOf("-v", "-V")) return listOf("which") + args.drop(1)
        var i = 0
        while (i < args.size && args[i].startsWith("-")) {
            val option = args[i++]
            if (option == "--") break
            when {
                name == "time" && option in setOf("-p", "--portability", "-v", "--verbose", "--quiet") -> Unit
                name == "command" && option == "-p" -> Unit
                name == "nice" && option in setOf("-n", "--adjustment") -> {
                    if (args.getOrNull(i++)?.toIntOrNull() == null) return null
                }
                name == "timeout" && option in setOf("--preserve-status", "--foreground", "-v", "--verbose") -> Unit
                name == "timeout" && option in setOf("-s", "--signal", "-k", "--kill-after") -> {
                    val value = args.getOrNull(i++) ?: return null
                    if (value.isEmpty() || value.startsWith("-")) return null
                    if (option in setOf("-k", "--kill-after") && !DURATION.matches(value)) return null
                }
                else -> return null
            }
        }
        if (name == "timeout" && !DURATION.matches(args.getOrNull(i++) ?: return null)) return null
        val command = args.drop(i)
        if (command.isEmpty() || command.first().isEmpty() || (name == "env" && '=' in command.first())) return null
        return command
    }

    private fun execution(words: List<String>, name: String): String? {
        val args = words.drop(1)
        val runs = name in EXECUTORS || name in ShellCommand.EVAL || name in AWK || name == "sed" || when (name) {
            "find" -> args.any { it.startsWith("-exec") || it.startsWith("-ok") }
            "fd", "fdfind" -> args.any { it.startsWith("--exec") || short(it, "xX") }
            "rg" -> args.any { abbreviates(it, "--pre") || abbreviates(it, "--pre-glob") }
            "sort" -> args.any { abbreviates(it, "--compress-program") }
            "git" -> gitExecution(words)
            "tar" -> args.firstOrNull()?.let { !it.startsWith("-") && it.any { c -> c in "IF" } } == true || commandOptions(
                if (args.firstOrNull()?.startsWith("-") == false) listOf("-${args.first()}") + args.drop(1) else args,
                "bfgCHIKLNFTVX", TAR_VALUED,
            ).any { (option, value) ->
                option in setOf("-I", "-F") || TAR_EXECUTION_OPTIONS.any { abbreviates(option, it) } ||
                    abbreviates(option, "--checkpoint-action") && value?.startsWith("exec") == true
            }
            "rsync" -> commandOptions(args, "efBTM", RSYNC_VALUED).any { (option, _) ->
                option == "-e" || abbreviates(option, "--rsh") || abbreviates(option, "--rsync-path")
            }
            "socat" -> args.any { arg -> arg.split("!!").any { it.substringBefore(':').substringBefore(',').lowercase() in setOf("exec", "system", "shell") } }
            else -> false
        }
        return if (runs) "$name can execute commands that can't be checked" else null
    }

    /** Options without their values, stopping at `--`; an attached short-option value ends its bundle. */
    private fun commandOptions(
        args: List<String>, shortValues: String, longValues: Set<String>, optionalShortValues: String = "", stopAtTerminator: Boolean = true,
    ): List<Pair<String, String?>> = buildList {
        var i = 0
        while (i < args.size) {
            val arg = args[i++]
            if (arg == "--") if (stopAtTerminator) break else continue
            if (arg.startsWith("--")) {
                val value = if ('=' in arg) arg.substringAfter('=') else if (arg in longValues) args.getOrNull(i++) else null
                add(arg.substringBefore('=') to value)
            } else if (arg.startsWith("-")) {
                for (j in 1 until arg.length) {
                    val letter = arg[j]
                    if (letter in shortValues || letter in optionalShortValues) {
                        add("-$letter" to (arg.substring(j + 1).ifEmpty { if (letter in shortValues) args.getOrNull(i++).orEmpty() else "" }))
                        break
                    }
                    add("-$letter" to null)
                }
            }
        }
    }

    private fun gitExecution(words: List<String>): Boolean {
        val (sub, rest) = gitSubcommand(words) ?: return true
        val shortValues = when (sub) {
            "clone" -> "bcuoj"
            "fetch" -> "jo"
            "ls-remote" -> "o"
            "pull" -> "sXjo"
            "push" -> "o"
            "rebase" -> "xsXC"
            "difftool", "mergetool" -> "xtOSG"
            "grep" -> "efmABC"
            else -> "SGOL"
        }
        val optionalShortValues = when (sub) {
            "rebase" -> "S"
            "grep" -> "O"
            else -> "U"
        }
        // Git may take `--` as an option's value and keep parsing, so words after `--` are read as options too.
        val options = commandOptions(rest, shortValues, GIT_SUBCOMMAND_VALUED[sub].orEmpty(), optionalShortValues, stopAtTerminator = false)
        // Git accepts one-letter long-option prefixes; ambiguous prefixes also stay unchecked.
        // Exact options win over prefixes; a flag given a value is still read as an abbreviation.
        val complete = when (sub) {
            in GIT_TEXT_SUBCOMMANDS -> mapOf("--text" to false)
            "send-email" -> mapOf("--to" to true, "--cc" to true, "--bcc" to true)
            else -> emptyMap()
        }
        // Every long word is also read as an option, so a value-arity mistake can't hide one.
        val longs = rest.filter { it.startsWith("--") && it.length > 2 }
            .map { it.substringBefore('=') to (if ('=' in it) it.substringAfter('=') else null) }
        fun has(vararg names: String) = (options + longs).any { (option, value) ->
            val exact = complete[option]
            names.any { option == it || (exact == null || !exact && value != null) && option.startsWith("--") && option.length > 2 && it.startsWith(option) }
        }
        fun smtpCommand() = options.any { (option, value) ->
            option.length > 2 && option.startsWith("--") && "--smtp-server".startsWith(option) && (value == null || value.startsWith("/") || value.startsWith("~"))
        }
        return when (sub) {
            "fetch", "pull" -> has("--upload-pack")
            "clone" -> has("--upload-pack", "-u", "-c", "--config")
            "ls-remote" -> has("--upload-pack", "--exec")
            "push" -> has("--receive-pack", "--exec")
            "rebase" -> has("--exec", "-x")
            "archive" -> has("--exec")
            "send-email" -> has("--to-cmd", "--cc-cmd", "--header-cmd", "--sendmail-cmd") || smtpCommand()
            "bisect" -> rest.firstOrNull() == "run"
            "difftool", "mergetool" -> has("-x", "--extcmd", "-t", "--tool")
            "submodule" -> rest.filter { it != "--" }.dropWhile { it in setOf("-q", "--quiet", "--cached") }.firstOrNull() == "foreach"
            "filter-branch" -> true
            "grep" -> has("-O", "--open-files-in-pager", "--ext-diff", "--textconv")
            "log", "diff", "show", "blame", "cat-file", "whatchanged" -> has("--ext-diff", "--textconv")
            else -> sub.startsWith('!')
        }
    }

    /** Whether [a] is a short option bundle like `-vf` holding any of [letters]. */
    private fun short(a: String, letters: String) = a.startsWith("-") && !a.startsWith("--") && a.drop(1).any { it in letters }

    private fun inline(words: List<String>, name: String): String? {
        val args = words.drop(1)
        if (args.isNotEmpty() && args.all { it == "--version" || it == "--help" }) return null
        if (name == "deno" || name == "bun") return "$name's execution mode can't be checked"
        var i = 0
        while (i < args.size) {
            val option = args[i]
            when {
                option == "--" && (name in POSIX_SHELLS || name == "python" || name == "node") -> { i++; break }
                option == "-" -> return "$name runs code from its input"
                name in POSIX_SHELLS && option in setOf("-o", "+o") -> {
                    if (args.getOrNull(++i) !in SHELL_OPTIONS) return "$name's shell option can't be checked"
                }
                name in POSIX_SHELLS && option.length > 1 && option.first() in "-+" && option.drop(1).all { it in "aefnuvx" } -> Unit
                option.startsWith("-") || (name in SHELLS && option.startsWith("+")) -> return "$name's options can run code or can't be checked"
                else -> break
            }
            i++
        }
        val script = args.getOrNull(i)
        val input = script?.let(::path)?.lowercase()
        return if (input == null || input == "-" || input == "/dev" || input.startsWith("/dev/") ||
            input == "/proc" || input.startsWith("/proc/") || input.startsWith("fd:") || ".." in input.split('/')) "$name runs code from its input" else null
    }

    private fun high(words: List<String>, name: String): String? {
        val args = words.drop(1)
        return when {
            name in DESTRUCTIVE -> DESTRUCTIVE[name]
            name == "chmod" && args.any { it == "--recursive" || short(it, "R") } -> "chmod -R changes permissions recursively"
            name == "find" && "-delete" in args -> "find deletes files"
            name == "git" -> gitSubcommand(words)?.let { (sub, rest) ->
                fun has(long: String, letters: String) = rest.any { it == long || short(it, letters) }
                when {
                    sub == "push" && (has("--delete", "fd") || rest.any { it.startsWith("--force") || it == "--mirror" || it == "--prune" || it.startsWith("+") || it.startsWith(":") }) ->
                        "Rewrites or deletes remote history"
                    sub == "reset" && "--hard" in rest -> "Discards uncommitted changes"
                    sub == "clean" -> "Deletes untracked files"
                    sub == "branch" && (rest.any { short(it, "D") } || has("--delete", "d") && has("--force", "f")) -> "Deletes a branch"
                    sub == "stash" && rest.firstOrNull() in setOf("drop", "clear") -> "Deletes stashed changes"
                    sub == "checkout" && ("--" in rest || "." in rest || has("--force", "f")) || sub == "restore" -> "Discards changes to files"
                    sub == "switch" && (has("--force", "f") || "--discard-changes" in rest) -> "Discards changes to files"
                    sub == "filter-branch" -> "Rewrites history"
                    else -> null
                }
            }
            else -> null
        }
    }

    private fun low(words: List<String>, name: String): Boolean {
        val args = words.drop(1)
        if (args.isNotEmpty() && args.all { it == "--version" || it == "--help" }) return true
        if (name == "git") return gitSubcommand(words)?.let { (sub, rest) -> gitReadOnly(sub, rest) } == true
        if (name !in READ_ONLY) return false
        if (args.isNotEmpty() && name in NO_ARGS) return false
        val unsafe = UNSAFE_FLAGS[name].orEmpty()
        return args.none { a -> unsafe.any { u -> a == u || abbreviates(a, u) || (u.length == 2 && short(a, u.substring(1))) } }
    }

    /** Whether [a] is [long] or an abbreviation of it, which getopt accepts, e.g. `--out=x` for `--output`. */
    private fun abbreviates(a: String, long: String) = long.startsWith("--") && a.substringBefore('=').let { it.length > 3 && long.startsWith(it) }

    private fun gitReadOnly(sub: String, rest: List<String>): Boolean = when (sub) {
        "status", "log", "diff", "show", "blame", "rev-parse", "ls-files", "describe", "shortlog", "show-ref", "cat-file", "merge-base", "grep", "whatchanged" ->
            rest.none { abbreviates(it, "--output") || abbreviates(it, "--ext-diff") || it.startsWith("-O") || it.startsWith("--open-files") }
        "branch" -> rest.all { it in setOf("-a", "-r", "-v", "-vv", "--all", "--remotes", "--list", "--show-current", "-l") }
        "remote" -> rest.all { it == "-v" || it == "--verbose" }
        "tag" -> rest.all { it == "-l" || it == "--list" }
        "stash" -> rest.firstOrNull() == "list" || rest.firstOrNull() == "show"
        "config" -> rest.any { it == "--get" || it == "--list" || it == "-l" || it == "--get-all" }
        "reflog" -> rest.isEmpty() || rest.first() == "show"
        else -> false
    }

    /** The subcommand after known global options; null if configuration or an unknown option can change execution. */
    private fun gitSubcommand(words: List<String>, allowConfig: Boolean = false): Pair<String, List<String>>? {
        var i = 1
        while (i < words.size && words[i].startsWith("-")) {
            val option = words[i]
            when {
                option == "--" -> { i++; break }
                option in setOf("--version", "--help", "-v", "-h") -> return option to words.drop(i + 1)
                !allowConfig && (option.startsWith("-c") || GIT_CONFIG.any { option == it || option.startsWith("$it=") }) -> return null
                option in GIT_VALUED -> {
                    if (words.getOrNull(++i) == null) return null
                }
                option.startsWith("-C") || option.startsWith("-c") || GIT_VALUED.any { it.startsWith("--") && option.startsWith("$it=") } -> Unit
                option in GIT_FLAGS -> Unit
                else -> return null
            }
            i++
        }
        return words.getOrNull(i)?.let { it to words.drop(i + 1) }
    }

    /** A path argument that leaves the workspace: absolute outside [roots], under `~`, or climbing with `..`. */
    private fun outside(arg: String, roots: List<String>): Boolean {
        val path = if (arg.startsWith("-") && '=' in arg) arg.substringAfter('=') else arg
        return when {
            path == "/dev/null" -> false
            path.startsWith("~") -> true
            path.startsWith("/") -> roots.none { path == it || path.startsWith("$it/") } || ".." in path.split('/')
            else -> ".." in path.split('/')
        }
    }

    private val SHELLS = setOf("bash", "sh", "zsh", "dash", "fish", "ksh", "ash", "mksh", "yash")
    private val POSIX_SHELLS = setOf("bash", "sh", "zsh", "dash", "ksh")
    private val SHELL_OPTIONS = setOf("errexit", "noglob", "noclobber", "nounset", "pipefail", "posix", "verbose", "xtrace")
    private val OTHER_SHELLS = setOf("cmd", "powershell", "pwsh", "csh", "tcsh", "wsl", "nu", "elvish", "xonsh", "osh", "oil")
    private val VERSIONED = Regex("(python|ruby|perl|node|php|lua)[0-9.]*")
    private val GIT_VALUED = setOf("-C", "-c", "--git-dir", "--work-tree", "--namespace", "--exec-path", "--config-env", "--super-prefix")
    private val GIT_CONFIG = setOf("--exec-path", "--config-env", "--super-prefix")
    private val GIT_FLAGS = setOf("-P", "-p", "--paginate", "--no-pager", "--bare", "--no-optional-locks", "--no-replace-objects",
        "--literal-pathspecs", "--glob-pathspecs", "--noglob-pathspecs", "--icase-pathspecs", "--no-lazy-fetch", "--no-advice")
    private val INTERPRETERS = setOf("python", "python3", "node", "ruby", "perl", "php", "deno", "bun", "osascript", "lua", "rscript", "r", "julia", "swift", "kotlin")
    private val GIT_TEXT_SUBCOMMANDS = setOf("diff", "log", "show", "grep", "whatchanged", "blame")
    /** Long options that take a separate value, per git subcommand; others never swallow the next word. */
    private val GIT_SUBCOMMAND_VALUED: Map<String, Set<String>> = run {
        val history = setOf("--grep", "--author", "--output")
        mapOf(
            "clone" to setOf("--upload-pack", "--config", "--branch", "--origin", "--depth", "--filter", "--template", "--reference", "--separate-git-dir", "--jobs"),
            "fetch" to setOf("--upload-pack", "--depth", "--filter", "--jobs"),
            "pull" to setOf("--upload-pack", "--depth", "--filter", "--strategy", "--strategy-option"),
            "ls-remote" to setOf("--upload-pack", "--exec", "--sort", "--server-option"),
            "push" to setOf("--receive-pack", "--exec", "--repo", "--push-option"),
            "rebase" to setOf("--exec", "--onto", "--strategy", "--strategy-option"),
            "difftool" to setOf("--extcmd", "--tool"),
            "mergetool" to setOf("--tool"),
            "send-email" to setOf("--to-cmd", "--cc-cmd", "--header-cmd", "--sendmail-cmd", "--smtp-server", "--to", "--cc", "--bcc"),
            "archive" to setOf("--exec", "--remote", "--prefix", "--output"),
            "commit" to setOf("--message", "--file", "--author"),
            "submodule" to setOf("--branch"),
            "log" to history, "show" to history, "whatchanged" to history, "diff" to setOf("--output"),
        )
    }
    private val TAR_EXECUTION_OPTIONS = setOf("--to-command", "--use-compress-program", "--info-script", "--new-volume-script", "--rsh-command")
    private val TAR_VALUED = TAR_EXECUTION_OPTIONS + setOf("--checkpoint-action", "--file", "--directory", "--exclude", "--files-from", "--exclude-from", "--format")
    private val RSYNC_VALUED = setOf("--rsh", "--rsync-path", "--filter", "--exclude", "--include", "--exclude-from", "--include-from", "--files-from", "--log-file", "--out-format", "--remote-option")
    private val AWK = setOf("awk", "gawk", "mawk", "nawk")
    private val WRAPPERS = setOf("time", "nohup", "builtin", "nice", "exec", "timeout", "env", "command")
    private val DURATION = Regex("[0-9]+(?:\\.[0-9]+)?[smhd]?")
    private val EXECUTORS = setOf(
        "xargs", "sudo", "doas", "watch", "parallel", "ssh", "rsh", "script", "su", "chroot", "flock", "stdbuf", "unbuffer",
        "setsid", "runuser", "nsenter", "pkexec", "busybox", "toybox", "expect", "tclsh", "wish", "sshpass", "at", "batch",
        "taskset", "numactl", "ionice", "chronic", "daemon", "start-stop-daemon", "open", "xdg-open", "sensible-browser", "!",
        "trap", "fc", "fg", "bg", "mapfile", "readarray", "alias", "unalias", "hash", "enable", "set", "shopt",
        "export", "declare", "typeset", "local",
    )
    private val READ_ONLY = setOf(
        "ls", "cat", "head", "tail", "wc", "grep", "egrep", "fgrep", "rg", "tree", "du", "df", "pwd", "echo", "printf", "which",
        "whereis", "type", "file", "stat", "diff", "cmp", "uniq", "cut", "tr", "date", "whoami", "hostname", "uname", "basename",
        "dirname", "realpath", "readlink", "true", "false", "test", "[", "nl", "column", "jq", "sort", "find", "fd", "ps", "uptime",
        "id", "groups", "md5", "md5sum", "shasum", "sha256sum", "sleep", "seq", "env", "printenv",
    )
    private val NO_ARGS = setOf("hostname", "env")
    private val UNSAFE_FLAGS = mapOf(
        "sort" to listOf("-o", "--output"),
        "date" to listOf("-s", "--set"),
        "tree" to listOf("-o"),
        "find" to listOf("-fprint", "-fprint0", "-fprintf", "-fls"),
    )
    private val DESTRUCTIVE = mapOf(
        "rm" to "rm deletes files", "rmdir" to "rmdir deletes folders", "shred" to "shred destroys files", "sudo" to "sudo runs as root",
        "su" to "su switches user", "doas" to "doas runs as root", "dd" to "dd writes raw data", "kill" to "kill stops processes",
        "pkill" to "pkill stops processes", "killall" to "killall stops processes", "shutdown" to "shutdown turns the machine off",
        "reboot" to "reboot restarts the machine", "halt" to "halt stops the machine", "launchctl" to "launchctl changes system services",
        "systemctl" to "systemctl changes system services", "diskutil" to "diskutil changes disks", "chown" to "chown changes file owners",
        "iptables" to "iptables changes the firewall", "crontab" to "crontab changes scheduled jobs", "truncate" to "truncate empties files",
    )
    private val KNOWN_CHANGES = setOf("sed", "awk", "chmod", "curl", "wget", "mv", "cp", "mkdir", "touch", "ln", "tee", "git", "npm", "pip", "brew")
    private val SUBCOMMANDS = setOf(
        "docker", "podman", "npm", "pnpm", "yarn", "bun", "gh", "brew", "kubectl", "cargo", "go", "pip", "pip3", "uv", "deno",
        "kotlin", "gradle", "swift", "xcrun", "make", "just", "terraform", "aws", "gcloud", "fly", "kinuvo",
    )
}
