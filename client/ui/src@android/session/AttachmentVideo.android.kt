package kinuvo.ui.session

import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.composables.ui.components.Text
import java.io.File
import kinuvo.ui.design.Spinner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64

@Composable
internal actual fun AttachmentVideo(base64: String, modifier: Modifier) {
    val context = LocalContext.current
    var file by remember(base64) { mutableStateOf<File?>(null) }
    var failed by remember(base64) { mutableStateOf(false) }
    LaunchedEffect(base64, context) {
        var temporary: File? = null
        try {
            withContext(Dispatchers.IO) {
                val target = File.createTempFile("session-video-", ".mp4", context.cacheDir)
                temporary = target
                target.writeBytes(Base64.decode(base64))
            }
            file = temporary
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            withContext(Dispatchers.IO + NonCancellable) { temporary?.delete() }
        }
    }

    Box(modifier, contentAlignment = Alignment.Center) {
        val video = file
        when {
            failed -> Text("Couldn’t play this video")
            video == null -> Spinner()
            else -> AndroidView(
                factory = {
                    VideoView(it).apply {
                        val controls = MediaController(it).also { control -> control.setAnchorView(this) }
                        setMediaController(controls)
                        setOnPreparedListener { seekTo(1); controls.show(0) }
                        setOnErrorListener { _, _, _ -> failed = true; true }
                        setVideoPath(video.absolutePath)
                    }
                },
                modifier = Modifier.matchParentSize(),
                onRelease = { it.stopPlayback() },
                update = {},
            )
        }
    }
}
