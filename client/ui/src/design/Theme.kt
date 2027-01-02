package kinuvo.ui.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.composables.compose.ripple.rememberRippleIndication
import com.composables.interactioncapabilities.currentInteractionCapabilities
import kinuvo.protocol.device.Platform
import kinuvo.protocol.device.currentPlatform
import com.composables.ui.theme.*
import com.composeunstyled.LocalTextStyle
import com.composeunstyled.theme.Theme
import com.composeunstyled.theme.ThemeToken
import com.composeunstyled.theme.buildTheme
import kotlin.math.pow
import org.jetbrains.compose.resources.Font
import ui.generated.resources.Res
import ui.generated.resources.libron_bold
import ui.generated.resources.libron_bolditalic
import ui.generated.resources.libron_italic
import ui.generated.resources.libron_regular

/** Kinuvo-only color tokens, on top of the Composables UI ones. */
val accentColor = ThemeToken<Color>("accent")
val onAccentColor = ThemeToken<Color>("on_accent")
val sidebarColor = ThemeToken<Color>("sidebar")
val railColor = ThemeToken<Color>("rail")
val subtleColor = ThemeToken<Color>("subtle")
/** The selected option of a [Segmented] control, raised above its [subtleColor] track. */
val segmentColor = ThemeToken<Color>("segment")
val codeColor = ThemeToken<Color>("code")
val onCodeColor = ThemeToken<Color>("on_code")
val warningColor = ThemeToken<Color>("warning")
val successColor = ThemeToken<Color>("success")

private class Palette(
    val background: Color, val sidebar: Color, val rail: Color, val panel: Color, val field: Color, val subtle: Color,
    val text: Color, val muted: Color, val border: Color, val accent: Color, val onAccent: Color,
    val code: Color, val onCode: Color, val destructive: Color, val warning: Color, val success: Color,
)

private val Light = Palette(
    background = Color(0xFFFAF9F5), sidebar = Color(0xFFF3F1EA), rail = Color(0xFFE3DFD4), panel = Color.White, field = Color.White,
    subtle = Color(0xFFF0EEE6), text = Color(0xFF1F1E1B), muted = Color(0xFF6E6A63), border = Color(0xFFE3E0D6),
    accent = Color(0xFFB4532F), onAccent = Color.White, code = Color(0xFFF3F1EA), onCode = Color(0xFF2B2A27),
    destructive = Color(0xFFC0392B), warning = Color(0xFF946010), success = Color(0xFF2A7A52),
)

private val Dark = Palette(
    background = Color(0xFF262624), sidebar = Color(0xFF1F1E1D), rail = Color(0xFF131211), panel = Color(0xFF30302E), field = Color(0xFF30302E),
    subtle = Color(0xFF353533), text = Color(0xFFEDEDE6), muted = Color(0xFF9C9A92), border = Color(0xFF3F3E3B),
    accent = Color(0xFFD97757), onAccent = Color(0xFF1F1E1B), code = Color(0xFF1C1B1A), onCode = Color(0xFFE6E4DC),
    destructive = Color(0xFFF07167), warning = Color(0xFFF6C177), success = Color(0xFF7FD1A0),
)

private fun Palette.withAccent(accent: Color) = Palette(
    background, sidebar, rail, panel, field, subtle, text, muted, border,
    accent, if (accent.luminance() > 0.4f) Color(0xFF1F1E1B) else Color.White, code, onCode, destructive, warning, success,
)

/** The accent for text and links: darkened on light backgrounds until it is readable, e.g. a yellow Agent's. */
internal val accentTextColor: Color @Composable get() {
    val accent = color(accentColor)
    val luminance = accent.luminance()
    if (color(backgroundColor).luminance() < 0.5f || luminance <= READABLE_LUMINANCE) return accent
    return lerp(Color.Black, accent, (READABLE_LUMINANCE / luminance).pow(1 / 2.2f))
}

/** About 4.5:1 on white. */
private const val READABLE_LUMINANCE = 0.165f

private val LocalAccent = compositionLocalOf<Color?> { null }

/** Overrides the platform's interaction mode, e.g. so JVM UI tests render the phone layout. */
internal val LocalForcedInteractionMode = compositionLocalOf<InteractionMode?> { null }

/** Overrides [isSystemInDarkTheme], e.g. so JVM UI tests render a known theme regardless of the host's own appearance. */
internal val LocalForcedDarkTheme = compositionLocalOf<Boolean?> { null }

/**
 * Whether sheets blur the screen behind them. Off on desktop, where blur layers would hide the native web views drawn
 * below Compose, and in JVM UI tests, since software rendering redraws it every frame.
 */
internal val LocalBackdropBlur = compositionLocalOf { currentPlatform != Platform.MacOS && currentPlatform != Platform.Windows && currentPlatform != Platform.Linux }

@androidx.compose.runtime.Composable
internal fun backdropBlurEnabled() = LocalBackdropBlur.current

/**
 * The type scale, each a step larger on touch screens. Headings and body set in Libron, the brand serif; the small print
 * ([secondary], [caption], [overline]) in Inter, which holds up better at those sizes.
 */
object TextStyles {
    val headline: TextStyle @Composable get() = libron(22, 20)
    val title: TextStyle @Composable get() = libron(17, 16)
    val callout: TextStyle @Composable get() = libron(16, 15)
    val label: TextStyle @Composable get() = libron(15, 14)
    val secondary: TextStyle @Composable get() = inter(14, 13)
    val caption: TextStyle @Composable get() = inter(13, 12)
    val overline: TextStyle @Composable get() = inter(12, 11)

    @Composable private fun touch() = LocalInteractionMode.current == InteractionMode.Touch
    @Composable private fun libron(touch: Int, pointer: Int) = LocalTextStyle.current.copy(fontSize = (if (touch()) touch else pointer).sp, lineHeight = 1.4.em)
    @Composable private fun inter(touch: Int, pointer: Int) = libron(touch, pointer).copy(fontFamily = interFamily(), fontWeight = FontWeight.Normal)
}

val MonoStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp)

private val KinuvoThemeComposable = buildTheme {
    name = "Kinuvo"
    val dark = LocalColorScheme.current == ColorScheme.Dark
    val base = if (dark) Dark else Light
    val p = LocalAccent.current?.let { base.withAccent(it) } ?: base
    val touch = (LocalForcedInteractionMode.current ?: interactionMode(currentPlatform, currentInteractionCapabilities().hasPointer)) == InteractionMode.Touch

    properties[colors] = mapOf(
        backgroundColor to p.background,
        onBackgroundColor to p.text,
        panelColor to p.panel,
        onPanelColor to p.text,
        mutedColor to p.muted,
        primaryColor to p.accent,
        onPrimaryColor to p.onAccent,
        secondaryColor to p.subtle,
        onSecondaryColor to p.text,
        controlColor to p.subtle,
        onControlColor to p.muted,
        thumbColor to Color.White,
        switchTrackColor to p.border,
        switchSelectedTrackColor to p.accent,
        switchThumbColor to Color.White,
        selectedControlColor to (if (dark) Color(0xFF3A3A37) else Color(0xFFE8E5DC)),
        onSelectedControlColor to p.text,
        destructiveColor to p.destructive,
        onDestructiveColor to Color.White,
        borderColor to p.border,
        fieldColor to p.field,
        onFieldColor to p.text,
        scrimColor to Color.Black.copy(alpha = if (dark) 0.6f else 0.4f),
        ringColor to p.accent.copy(alpha = 0.5f),
        accentColor to p.accent,
        onAccentColor to p.onAccent,
        sidebarColor to p.sidebar,
        railColor to p.rail,
        subtleColor to p.subtle,
        segmentColor to (if (dark) Color(0xFF4A4A46) else p.panel),
        codeColor to p.code,
        onCodeColor to p.onCode,
        warningColor to p.warning,
        successColor to p.success,
    )
    val selection = TextSelectionColors(handleColor = p.accent, backgroundColor = p.accent.copy(alpha = 0.28f))
    defaultTextSelectionColors = selection
    properties[textSelectionColors] = mapOf(com.composables.ui.theme.defaultTextSelectionColors to selection)
    properties[shapes] = mapOf(
        smallShape to RoundedCornerShape(Radius.small),
        mediumShape to RoundedCornerShape(Radius.medium),
        largeShape to RoundedCornerShape(Radius.large),
        buttonShape to RoundedCornerShape(if (touch) Radius.touchButton else Radius.button),
        dialogShape to RoundedCornerShape(Radius.large),
        sheetShape to RoundedCornerShape(topStart = Radius.sheet, topEnd = Radius.sheet),
        menuShape to RoundedCornerShape(Radius.menu),
        fieldShape to RoundedCornerShape(if (touch) Radius.touchField else Radius.medium),
    )
    properties[shadows] = mapOf(
        raisedShadow to Shadow(radius = 12.dp, color = Color.Black, offset = DpOffset(0.dp, 2.dp), alpha = if (dark) 0.3f else 0.08f),
        overlayShadow to Shadow(radius = 24.dp, color = Color.Black, offset = DpOffset(0.dp, 8.dp), alpha = if (dark) 0.4f else 0.16f),
    )
    properties[alphas] = mapOf(disabledAlpha to 0.4f)

    val fontFamily = FontFamily(
        Font(Res.font.libron_regular, FontWeight.Normal),
        Font(Res.font.libron_bold, FontWeight.Bold),
        Font(Res.font.libron_italic, FontWeight.Normal, FontStyle.Italic),
        Font(Res.font.libron_bolditalic, FontWeight.Bold, FontStyle.Italic),
    )
    defaultTextStyle = TextStyle(fontFamily = fontFamily, fontSize = if (touch) 17.sp else 14.sp, lineHeight = 1.5.em, fontWeight = FontWeight.Normal)
    defaultContentColor = p.text
    val ripple = HapticIndication(rememberRippleIndication(p.text.copy(alpha = 0.08f)), touch)
    defaultIndication = ripple
    properties[indications] = mapOf(
        com.composables.ui.theme.defaultIndication to ripple,
        inverseIndication to HapticIndication(rememberRippleIndication(p.background.copy(alpha = 0.12f)), touch),
    )

    extend { content ->
        CompositionLocalProvider(LocalInteractionMode provides if (touch) InteractionMode.Touch else InteractionMode.Pointer) {
            content()
        }
    }
}

internal fun interactionMode(platform: Platform, hasPointer: Boolean): InteractionMode = when (platform) {
    Platform.Android, Platform.IOS -> InteractionMode.Touch
    Platform.Web -> if (hasPointer) InteractionMode.Pointer else InteractionMode.Touch
    else -> InteractionMode.Pointer
}

/** Kinuvo design system root: Composables UI tokens with the Kinuvo palette, following the system dark mode. [accent] overrides the palette's. */
@Composable
fun KinuvoTheme(dark: Boolean = isSystemInDarkTheme(), accent: Color? = null, content: @Composable () -> Unit) {
    val resolvedDark = LocalForcedDarkTheme.current ?: dark
    CompositionLocalProvider(LocalColorScheme provides if (resolvedDark) ColorScheme.Dark else ColorScheme.Light, LocalAccent provides accent) {
        KinuvoThemeComposable(content)
    }
}

/** Shorthand for reading a color token: `color(accentColor)`. */
@Composable
fun color(token: ThemeToken<Color>): Color = Theme[colors][token]
