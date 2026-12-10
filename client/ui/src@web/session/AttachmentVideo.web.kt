package kinuvo.ui.session

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
internal actual fun AttachmentVideo(base64: String, modifier: Modifier) = WebAttachmentVideo(base64, modifier)
