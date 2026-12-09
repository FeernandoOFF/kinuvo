package kinuvo.ui.updates

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import com.composables.ui.components.*
import com.composables.ui.theme.*
import kinuvo.app.updates.AppUpdates
import kinuvo.app.updates.InstallFailure
import kinuvo.app.updates.UpdateState
import kinuvo.app.updates.UpdatedEvent
import kinuvo.ui.design.*
import kotlinx.coroutines.delay
import org.koin.compose.koinInject

/**
 * The app's own updates as a strip below calls and the connection: ready to restart, a major version waiting for a
 * yes, the download the user approved, a failed install, and briefly the version just installed. Minor and patch
 * updates download unseen; "Later" hides the strip for a day or until the next version.
 */
@Composable
internal fun UpdateStrip(updates: AppUpdates = koinInject()) {
    val state by updates.state.collectAsState()
    var dismissed by remember { mutableStateOf<String?>(null) }
    var approved by remember { mutableStateOf<String?>(null) }
    var updated by remember { mutableStateOf<UpdatedEvent?>(null) }
    var failure by remember { mutableStateOf<InstallFailure?>(null) }
    LaunchedEffect(updates) {
        failure = updates.consumeInstallFailure()
        updated = updates.consumeUpdated()
    }
    LaunchedEffect(dismissed) { if (dismissed != null) { delay(LaterFor); dismissed = null } }

    failure?.let { f ->
        UpdateRow(Tone.Danger, Lucide.CircleX, if (f.exitCode == 126) "Update to ${f.version ?: "the new version"} was cancelled" else "Update to ${f.version ?: "the new version"} failed") {
            StripButton("Dismiss", primary = false) { failure = null }
        }
        return
    }
    when (val s = state) {
        is UpdateState.ReadyToRestart -> if (dismissed != s.version) {
            UpdateRow(Tone.Accent, Lucide.RefreshCw, if (s.byOtherInstance) "Kinuvo ${s.version} is installed" else "Kinuvo ${s.version} is ready") {
                StripButton("Later", primary = false) { dismissed = s.version }
                StripButton("Restart", primary = true, onClick = updates::restart)
            }
        }
        is UpdateState.AwaitingApproval -> if (dismissed != s.version) {
            UpdateRow(Tone.Accent, Lucide.Sparkles, "Kinuvo ${s.version}, a major update, is available") {
                StripButton("Later", primary = false) { dismissed = s.version }
                StripButton("Download", primary = true) { approved = s.version; updates.download() }
            }
        }
        is UpdateState.Downloading -> if (approved == s.version) {
            UpdateRow(Tone.Accent, null, "Downloading Kinuvo ${s.version}… ${s.percent.toInt()}%") {}
        }
        else -> updated?.let { u ->
            // Counted while shown, so a notice hidden behind another row still gets its full time.
            LaunchedEffect(u) { delay(UpdatedShownFor); updated = null }
            UpdateRow(Tone.Success, Lucide.CircleCheck, "Updated to Kinuvo ${u.version}") {}
        }
    }
}

@Composable
private fun UpdateRow(tone: Tone, icon: androidx.compose.ui.graphics.vector.ImageVector?, text: String, actions: @Composable () -> Unit) {
    val tint = tone.color()
    // Below a call and the connection, which need attention sooner.
    Strip("app-update", tint, priority = 10) {
        if (icon != null) Icon(icon, Modifier.size(16.dp), tint = tint) else Spinner(size = 14.dp, tint = tint)
        Text(text, Modifier.weight(1f), style = TextStyles.label, color = color(onBackgroundColor), singleLine = true, overflow = TextOverflow.Ellipsis)
        actions()
    }
}

@Composable
private fun StripButton(label: String, primary: Boolean, onClick: () -> Unit) =
    Button(onClick = onClick, style = if (primary) ButtonStyle.Primary else ButtonStyle.Ghost, buttonSize = ButtonSize.Small) { Text(label) }

private const val UpdatedShownFor = 6_000L
private const val LaterFor = 24 * 60 * 60 * 1000L
