package kinuvo.ui.session

import kinuvo.app.agent.*
import kinuvo.ui.settings.*
import kinuvo.app.session.*
import kinuvo.protocol.execution.ExecutionKind
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.execution.ExternalApprovalOption
import kinuvo.protocol.approval.PendingInteraction

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.*
import com.composables.ui.components.*
import com.composables.ui.theme.*
import kinuvo.ui.design.*

/**
 * Above an external Agent's composer: why it can't reply yet, with what fixes it, then what its harness waits on,
 * answered from any Device with access.
 */
@Composable
internal fun ExternalPrompts(state: ChatState, actions: ChatActions, modifier: Modifier = Modifier) {
    val agent = state.agent ?: return
    val harness = state.harness ?: "The harness"
    val host = agent.host ?: "its Server"
    val uri = LocalUriHandler.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.space8)) {
        state.capabilities?.chat?.takeIf { state.ended == null }?.takeUnless { it.actionable }?.let { chat ->
            val r = readiness(chat, harness, host, agent.name)
            if (ReadinessAction.CheckAgain in r.actions) Button(onClick = actions.onCheckHarness, style = ButtonStyle.Outlined, buttonSize = ButtonSize.Small) { Text("Check again") }
        }
        state.prompts.forEach { prompt ->
            key(prompt.id) {
                when (prompt) {
                    is PendingInteraction.HarnessApproval -> ExternalApprovalCard(prompt, harness, actions)
                    is PendingInteraction.Questions -> QuestionsCard(prompt, state.answers, actions.onEditAnswer, { actions.onExternal(prompt, InteractionAnswer.Questions(it)) }, skip = if (agent.executionKind == ExecutionKind.Remote) "Dismiss" else "Decline", attached = true)
                    is PendingInteraction.OpenLink -> RequestCard(Lucide.ExternalLink, "Open ${prompt.site}", prompt.message) {
                        Button({ uri.openUri(prompt.url); actions.onExternal(prompt, openLinkAnswer(true)) }) { Text("Open page") }
                        Button({ actions.onExternal(prompt, openLinkAnswer(false)) }, style = ButtonStyle.Ghost) { Text("Decline") }
                    }
                    is PendingInteraction.Approval, is PendingInteraction.Connect -> Unit
                    is PendingInteraction.Unsupported -> RequestCard(Lucide.MessageCircleQuestionMark, prompt.message, "Kinuvo can't show this request. Answer it in $harness on $host, or decline it.") {
                        Button(onClick = { actions.onExternal(prompt, declineAnswer) }, style = ButtonStyle.Ghost, contentColor = color(mutedColor)) { Text("Decline") }
                    }
                }
            }
        }
    }
}

/** A harness's permission request: what it's about, then one button per option it offered, with its own labels. */
@Composable
private fun ExternalApprovalCard(prompt: PendingInteraction.HarnessApproval, harness: String, actions: ChatActions) {
    HideMobileKeyboard(prompt.id)
    val question = approvalQuestion(prompt.title)
    val button: @Composable (ExternalApprovalOption, Modifier) -> Unit = { option, modifier ->
        val answer = { actions.onExternal(prompt, approvalAnswer(option.id)) }
        when (approvalOptionStyle(option.kind)) {
            ApprovalOptionStyle.Primary -> Button(onClick = answer, modifier, style = ButtonStyle.Primary) { Text(option.label) }
            ApprovalOptionStyle.Outlined -> Button(onClick = answer, modifier, style = ButtonStyle.Outlined) { Text(option.label) }
            ApprovalOptionStyle.Destructive -> Button(onClick = answer, modifier, style = ButtonStyle.Ghost, contentColor = color(destructiveColor)) { Text(option.label) }
        }
    }
    val (primary, others) = prompt.options.partition { approvalOptionStyle(it.kind) == ApprovalOptionStyle.Primary }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 480.dp
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.space10)) {
            RequestTitle(Lucide.ShieldAlert, question ?: "$harness wants to: ${prompt.title}", if (question != null) "$harness is waiting for your answer" else null, color(warningColor))
            prompt.description?.let { if (question != null) CommandBox(it, maxLines = 8) else Text(it, style = TextStyles.secondary, color = color(mutedColor)) }
            prompt.origin?.let { RequestOrigin(it, if (prompt.site != null) Lucide.ExternalLink else Lucide.Plug) }
            Actions(wide, primary = { m -> primary.forEach { button(it, m) } }, others = { m -> (if (wide) others.asReversed() else others).forEach { button(it, m) } })
        }
    }
}

@Composable
private fun RequestTitle(icon: ImageVector, title: String, detail: String?, tone: Color) =
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.space10)) {
        Box(Modifier.size(30.dp).background(tone.copy(alpha = 0.14f), CircleShape), contentAlignment = Alignment.Center) { Icon(icon, Modifier.size(16.dp), tint = tone) }
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Normal)
            detail?.let { Text(it, style = TextStyles.caption, color = color(mutedColor)) }
        }
    }

@Composable
private fun RequestOrigin(text: String, icon: ImageVector) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.space6)) {
    Icon(icon, Modifier.size(14.dp), tint = color(mutedColor))
    Text(text, style = TextStyles.caption, color = color(mutedColor), maxLines = 1)
}

@Composable
private fun RequestCard(icon: ImageVector, title: String, detail: String?, buttons: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.space10)) {
        RequestTitle(icon, title, null, color(accentColor))
        detail?.let { Text(it, style = TextStyles.secondary, color = color(mutedColor)) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.space8), verticalArrangement = Arrangement.spacedBy(Spacing.space8)) { buttons() }
    }
}
