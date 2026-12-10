package kinuvo.ui.design

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kinuvo.protocol.session.Attachment
import kinuvo.protocol.session.AttachmentData
import com.composables.icons.lucide.*
import com.composables.ui.components.*
import com.composables.ui.theme.*
import com.mikepenz.markdown.model.ImageData
import com.mikepenz.markdown.model.ImageTransformer
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import kinuvo.app.surface.SurfaceImages
import kinuvo.ui.session.attachmentImage
import kotlinx.coroutines.CancellationException
import org.intellij.markdown.MarkdownElementTypes.LINK_DESTINATION
import org.intellij.markdown.MarkdownElementTypes.LINK_TEXT
import org.intellij.markdown.IElementType
import org.intellij.markdown.ast.ASTNode
import org.koin.mp.KoinPlatform
import kotlin.io.encoding.Base64

private sealed interface Loaded {
    data object Loading : Loaded
    data object Failed : Loaded
    data class Ready(val bitmap: ImageBitmap, val mimeType: String, val base64: String) : Loaded
}

/** Opens a loaded Markdown image full screen, like an attachment; null leaves images inert. */
val LocalImagePreview = staticCompositionLocalOf<((AttachmentData) -> Unit)?> { null }

/** Data URIs decode here; web images come through the Server, like Surface images. */
@Composable
private fun loadImage(link: String): Loaded {
    val images = LocalSurfaceImages.current ?: remember { KoinPlatform.getKoinOrNull()?.getOrNull<SurfaceImages>() }
    return produceState<Loaded>(Loaded.Loading, link, images) {
        value = try {
            val image = if (link.startsWith("data:image/")) link.substringAfter("base64,", "").ifEmpty { null }
                ?.let { link.removePrefix("data:").substringBefore(';') to it }
                else images?.takeIf { link.startsWith("https://") || link.startsWith("http://") }?.get(link)?.let { it.mimeType to it.base64 }
            image?.let { (mime, base64) -> attachmentImage(Base64.decode(base64), fullSize = true)?.let { Loaded.Ready(it, mime, base64) } } ?: Loaded.Failed
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Loaded.Failed }
    }.value
}

internal object MarkdownImages : ImageTransformer {
    @Composable
    override fun transform(link: String): ImageData? = (loadImage(link) as? Loaded.Ready)?.let {
        ImageData(BitmapPainter(it.bitmap), Modifier.widthIn(max = 480.dp).previewable(link, "", it), contentScale = ContentScale.Fit)
    }
}

@Composable
private fun Modifier.previewable(link: String, alt: String, image: Loaded.Ready): Modifier {
    val preview = LocalImagePreview.current ?: return this
    return clickable {
        val ext = image.mimeType.substringAfter('/').substringBefore('+').replace("jpeg", "jpg")
        val name = alt.ifBlank { link.takeIf { it.startsWith("http") }?.substringBefore('?')?.substringAfterLast('/').orEmpty() }.ifBlank { "image" }
            .let { if ('.' in it) it else "$it.$ext" }
        preview(AttachmentData(Attachment("image:${link.hashCode()}", name, image.mimeType, image.base64.length / 4 * 3), image.base64))
    }
}

/** A standalone image; one that can't load becomes a link, so the reply is never blank. */
@Composable
internal fun MarkdownImageBlock(content: String, node: ASTNode) {
    val link = node.find(LINK_DESTINATION)?.getUnescapedTextInNode(content).orEmpty()
    val alt = node.find(LINK_TEXT)?.getUnescapedTextInNode(content)?.trim('[', ']').orEmpty()
    val uri = LocalUriHandler.current
    when (val image = loadImage(link)) {
        is Loaded.Ready -> Image(image.bitmap, alt, Modifier.widthIn(max = 480.dp).fillMaxWidth()
            .aspectRatio(image.bitmap.width.toFloat() / image.bitmap.height.coerceAtLeast(1)).previewable(link, alt, image), contentScale = ContentScale.Fit)
        Loaded.Loading -> Box(Modifier.size(120.dp, 80.dp), contentAlignment = Alignment.Center) {
            Icon(Lucide.Image, Modifier.size(24.dp), contentDescription = alt, tint = color(mutedColor))
        }
        Loaded.Failed -> Row(Modifier.clickable(enabled = link.startsWith("http")) { runCatching { uri.openUri(link) } },
            horizontalArrangement = Arrangement.spacedBy(Spacing.space8), verticalAlignment = Alignment.CenterVertically) {
            Icon(Lucide.ImageOff, Modifier.size(18.dp), tint = color(mutedColor))
            Text(alt.ifBlank { link.substringAfterLast('/').ifBlank { "Image" } }, color = color(accentColor))
        }
    }
}

private fun ASTNode.find(type: IElementType): ASTNode? = if (this.type == type) this else children.firstNotNullOfOrNull { it.find(type) }
