package kinuvo.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ArrowLeftRight
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.SquareTerminal
import com.composables.ui.components.Icon
import com.composables.ui.theme.*
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionKind

// Product marks from Lobe Icons, used only to name the products themselves.

private fun mark(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
    .addPath(addPathNodes(path), PathFillType.EvenOdd, fill = SolidColor(Color.Black)).build()

val ClaudeLogo: ImageVector by lazy { mark("Claude", "M4.709 15.955l4.72-2.647.08-.23-.08-.128H9.2l-.79-.048-2.698-.073-2.339-.097-2.266-.122-.571-.121L0 11.784l.055-.352.48-.321.686.06 1.52.103 2.278.158 1.652.097 2.449.255h.389l.055-.157-.134-.098-.103-.097-2.358-1.596-2.552-1.688-1.336-.972-.724-.491-.364-.462-.158-1.008.656-.722.881.06.225.061.893.686 1.908 1.476 2.491 1.833.365.304.145-.103.019-.073-.164-.274-1.355-2.446-1.446-2.49-.644-1.032-.17-.619a2.97 2.97 0 0 1 -.104 -.729L6.283.134 6.696 0l.996.134.42.364.62 1.414 1.002 2.229 1.555 3.03.456.898.243.832.091.255h.158V9.01l.128-1.706.237-2.095.23-2.695.08-.76.376-.91.747-.492.584.28.48.685-.067.444-.286 1.851-.559 2.903-.364 1.942h.212l.243-.242.985-1.306 1.652-2.064.73-.82.85-.904.547-.431h1.033l.76 1.129-.34 1.166-1.064 1.347-.881 1.142-1.264 1.7-.79 1.36.073.11.188-.02 2.856-.606 1.543-.28 1.841-.315.833.388.091.395-.328.807-1.969.486-2.309.462-3.439.813-.042.03.049.061 1.549.146.662.036h1.622l3.02.225.79.522.474.638-.079.485-1.215.62-1.64-.389-3.829-.91-1.312-.329h-.182v.11l1.093 1.068 2.006 1.81 2.509 2.33.127.578-.322.455-.34-.049-2.205-1.657-.851-.747-1.926-1.62h-.128v.17l.444.649 2.345 3.521.122 1.08-.17.353-.608.213-.668-.122-1.374-1.925-1.415-2.167-1.143-1.943-.14.08-.674 7.254-.316.37-.729.28-.607-.461-.322-.747.322-1.476.389-1.924.315-1.53.286-1.9.17-.632-.012-.042-.14.018-1.434 1.967-2.18 2.945-1.726 1.845-.414.164-.717-.37.067-.662.401-.589 2.388-3.036 1.44-1.882.93-1.086-.006-.158h-.055L4.132 18.56l-1.13.146-.487-.456.061-.746.231-.243 1.908-1.312-.006.006z") }

val CodexLogo: ImageVector by lazy { mark("Codex", "M8.086.457a6.105 6.105 0 0 1 3.046 -.415c1.333.153 2.521.72 3.564 1.7a.117 .117 0 0 0 .107 .029c1.408-.346 2.762-.224 4.061.366l.063.03.154.076c1.357.703 2.33 1.77 2.918 3.198.278.679.418 1.388.421 2.126a5.655 5.655 0 0 1 -.18 1.631 .167 .167 0 0 0 .04 .155 5.982 5.982 0 0 1 1.578 2.891c.385 1.901-.01 3.615-1.183 5.14l-.182.22a6.063 6.063 0 0 1 -2.934 1.851 .162 .162 0 0 0 -.108 .102c-.255.736-.511 1.364-.987 1.992-1.199 1.582-2.962 2.462-4.948 2.451-1.583-.008-2.986-.587-4.21-1.736a.145 .145 0 0 0 -.14 -.032c-.518.167-1.04.191-1.604.185a5.924 5.924 0 0 1 -2.595 -.622 6.058 6.058 0 0 1 -2.146 -1.781c-.203-.269-.404-.522-.551-.821a7.74 7.74 0 0 1 -.495 -1.283 6.11 6.11 0 0 1 -.017 -3.064 .166 .166 0 0 0 .008 -.074 .115 .115 0 0 0 -.037 -.064 5.958 5.958 0 0 1 -1.38 -2.202 5.196 5.196 0 0 1 -.333 -1.589 6.915 6.915 0 0 1 .188 -2.132c.45-1.484 1.309-2.648 2.577-3.493.282-.188.55-.334.802-.438.286-.12.573-.22.861-.304a.129 .129 0 0 0 .087 -.087A6.016 6.016 0 0 1 5.635 2.31C6.315 1.464 7.132.846 8.086.457zm-.804 7.85a.848 .848 0 0 0 -1.473 .842l1.694 2.965-1.688 2.848a.849 .849 0 0 0 1.46 .864l1.94-3.272a.849 .849 0 0 0 .007 -.854l-1.94-3.393zm5.446 6.24a.849 .849 0 0 0 0 1.695h4.848a.849 .849 0 0 0 0 -1.696h-4.848z") }

val GeminiLogo: ImageVector by lazy { mark("Gemini", "M20.616 10.835a14.147 14.147 0 0 1 -4.45 -3.001 14.111 14.111 0 0 1 -3.678 -6.452 .503 .503 0 0 0 -.975 0 14.134 14.134 0 0 1 -3.679 6.452 14.155 14.155 0 0 1 -4.45 3.001c-.65.28-1.318.505-2.002.678a.502 .502 0 0 0 0 .975c.684.172 1.35.397 2.002.677a14.147 14.147 0 0 1 4.45 3.001 14.112 14.112 0 0 1 3.679 6.453 .502 .502 0 0 0 .975 0c.172-.685.397-1.351.677-2.003a14.145 14.145 0 0 1 3.001 -4.45 14.113 14.113 0 0 1 6.453 -3.678 .503 .503 0 0 0 0 -.975 13.245 13.245 0 0 1 -2.003 -.678z") }

private val ClaudeOrange = Color(0xFFD97757)
private val GeminiBlue = Color(0xFF4285F4)

/** The product a harness runs, as a tile of [size]: its mark where Kinuvo knows it, a terminal or link otherwise. */
@Composable
internal fun HarnessLogo(kind: ExecutionKind, connection: ExecutionConnection? = null, size: Dp = 32.dp) {
    val command = (connection as? ExecutionConnection.Acp)?.command?.firstOrNull()?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
    val (icon, tint) = when {
        kind == ExecutionKind.ClaudeCode || command.startsWith("claude") -> ClaudeLogo to ClaudeOrange
        kind == ExecutionKind.Codex || command.startsWith("codex") -> CodexLogo to color(onBackgroundColor)
        command.startsWith("gemini") -> GeminiLogo to GeminiBlue
        kind == ExecutionKind.Remote -> Lucide.ArrowLeftRight to color(mutedColor)
        else -> Lucide.SquareTerminal to color(mutedColor)
    }
    LogoTile(icon, tint, size)
}

@Composable
internal fun LogoTile(icon: ImageVector, tint: Color = color(mutedColor), size: Dp = 32.dp) =
    Box(Modifier.size(size).background(color(subtleColor), RoundedCornerShape(size * 0.28f)), contentAlignment = Alignment.Center) {
        Icon(icon, Modifier.size(size * 0.56f), tint = tint)
    }
