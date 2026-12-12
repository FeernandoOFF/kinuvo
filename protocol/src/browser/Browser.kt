package kinuvo.protocol.browser

import kotlinx.serialization.Serializable
import kinuvo.protocol.agent.AgentId

@Serializable
data class BrowserOwner(val agentId: AgentId)

@Serializable
data class BrowserTab(val id: String, val agentId: AgentId, val title: String, val url: String,
    val takeover: Boolean = false, val thumbnail: String? = null)

@Serializable
data class BrowserElement(val ref: String, val role: String, val label: String,
    val value: String? = null, val options: List<String>? = null, val checked: Boolean? = null)

@Serializable
data class BrowserFrame(val tab: BrowserTab, val revision: String, val elements: List<BrowserElement> = emptyList(),
    val screenshot: String? = null, val width: Int = 1280, val height: Int = 800, val text: String = "")

@Serializable
enum class BrowserAction { Open, Capture, Navigate, Back, Forward, Resize, Click, Type, Key, Scroll, Wait, Close, Takeover }

/** Refs are valid only with the revision returned by Capture. User input requires Takeover. */
@Serializable
data class BrowserCommand(val owner: BrowserOwner, val action: BrowserAction, val tabId: String? = null,
    val revision: String? = null, val ref: String? = null, val text: String? = null, val x: Int? = null, val y: Int? = null,
    val take: Boolean? = null, val width: Int? = null, val height: Int? = null)

const val BrowserHomePage = "https://www.google.com"

/** What an address bar entry means: a URL as is, a bare host over HTTPS, anything else a Google search. */
fun browserAddress(typed: String): String {
    val text = typed.trim()
    val host = text.substringBefore('/').substringBefore('?').substringBefore(':')
    return when {
        text.isEmpty() -> "about:blank"
        Regex("^(https?://|about:)", RegexOption.IGNORE_CASE).containsMatchIn(text) -> text
        text.none { it.isWhitespace() } && (host == "localhost" || ('.' in host && !host.startsWith('.') && !host.endsWith('.'))) -> "https://$text"
        else -> "https://www.google.com/search?q=" + text.encodeToByteArray().joinToString("") { b ->
            val c = (b.toInt() and 0xff).toChar()
            if (c.isLetterOrDigit() && c.code < 128 || c in "-._~") c.toString() else if (c == ' ') "+" else "%" + (b.toInt() and 0xff).toString(16).uppercase().padStart(2, '0')
        }
    }
}

val BrowserKeys = listOf("Tab", "Escape", "Backspace", "Delete", "ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight",
    "Enter", "Home", "End", "PageUp", "PageDown", "A", "C", "X", "Y", "Z")
val BrowserModifiers = listOf("Control", "Meta", "Alt", "Shift")
const val BrowserTextLimit = 16_384

/** A key chord the Browser accepts, such as `Enter` or `Control+A`; a bare letter needs Control or Meta. */
fun isBrowserKey(chord: String?): Boolean {
    val parts = chord?.split('+') ?: return false
    val modifiers = parts.dropLast(1)
    return parts.last() in BrowserKeys && modifiers.all { it in BrowserModifiers } &&
        (parts.last().length != 1 || "Control" in modifiers || "Meta" in modifiers)
}

@Serializable
data class BrowserPresentation(val headless: Boolean = true, val hidden: Boolean = false, val runningHeadless: Boolean? = null)

@Serializable
data class BrowserPresentationRequest(val owner: BrowserOwner, val headless: Boolean, val hidden: Boolean)
