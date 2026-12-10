package kinuvo.ui.session

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitViewController
import com.composables.ui.components.Text
import kinuvo.ui.design.Spinner
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.pause
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVKit.AVPlayerViewController
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.writeToFile
import kotlin.io.encoding.Base64

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
@Composable
internal actual fun AttachmentVideo(base64: String, modifier: Modifier) {
    var path by remember(base64) { mutableStateOf<String?>(null) }
    var failed by remember(base64) { mutableStateOf(false) }
    LaunchedEffect(base64) {
        var temporary: String? = null
        try {
            val target = withContext(Dispatchers.IO) {
                val bytes = Base64.decode(base64)
                val file = "${NSTemporaryDirectory()}session-video-${NSUUID().UUIDString}.mp4"
                temporary = file
                val data = if (bytes.isEmpty()) NSData() else bytes.usePinned {
                    NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong())
                }
                check(data.writeToFile(file, atomically = true)) { "Couldn't write temporary video file" }
                file
            }
            path = target
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            withContext(Dispatchers.IO + NonCancellable) {
                temporary?.let { NSFileManager.defaultManager.removeItemAtPath(it, null) }
            }
        }
    }

    Box(modifier, contentAlignment = Alignment.Center) {
        val video = path
        when {
            failed -> Text("Couldn’t play this video")
            video == null -> Spinner()
            else -> key(video) {
                UIKitViewController(
                    factory = {
                        AVPlayerViewController().apply {
                            showsPlaybackControls = true
                            player = AVPlayer.playerWithURL(NSURL.fileURLWithPath(video))
                        }
                    },
                    modifier = Modifier.matchParentSize(),
                    onRelease = { controller ->
                        controller.player?.pause()
                        controller.player?.replaceCurrentItemWithPlayerItem(null)
                        controller.player = null
                    },
                )
            }
        }
    }
}
