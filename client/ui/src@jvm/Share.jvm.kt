package kinuvo.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import dev.nucleusframework.share.ShareSheet
import kotlinx.coroutines.launch
import kinuvo.protocol.device.Platform
import kinuvo.protocol.device.currentPlatform
import java.io.File

@Composable
internal actual fun rememberShare(): ((String) -> Unit)? {
    val scope = rememberCoroutineScope()
    return remember(scope) {
        if (!textShareAvailable()) null else { content -> scope.launch { runCatching { textSharer(content) } } }
    }
}

/** Linux has no share sheet for text (the portal only offers "Open With"), so the UI keeps its copy action there. */
private fun textShareAvailable() = currentPlatform != Platform.Linux && runCatching { ShareSheet.isSupported }.getOrDefault(false)

/** Tests swap this to keep from opening the system share sheet. */
internal var textSharer: suspend (String) -> Unit = { content -> ShareSheet.share { text(content) } }

@Composable
internal actual fun rememberShareFile(): ((String) -> Unit)? = remember { { path -> fileRevealer(path) } }

/** Tests swap this to keep from opening a file manager. */
internal var fileRevealer: (String) -> Unit = ::revealInFileManager

private fun revealInFileManager(path: String) {
    runCatching {
        ProcessBuilder(when (currentPlatform) {
            Platform.MacOS -> listOf("open", "-R", path)
            Platform.Windows -> listOf("explorer.exe", "/select,$path")
            else -> listOf("xdg-open", File(path).parent)
        }).start()
    }
}
