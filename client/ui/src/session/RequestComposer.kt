package kinuvo.ui.session

import kinuvo.protocol.approval.InteractionId
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Hand
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageCircleQuestionMark
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.X
import com.composables.icons.lucide.Plug
import com.composables.icons.lucide.ExternalLink
import com.composables.ui.components.*
import com.composables.ui.theme.*
import kinuvo.app.session.*
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.Question
import kinuvo.protocol.approval.Risk
import kinuvo.ui.design.*
import kinuvo.app.connection.ConnectState
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.foundation.text.input.rememberTextFieldState
import com.composeunstyled.theme.Theme

private val ComposerShape = RoundedCornerShape(Radius.composer)
private const val ArgumentLines = 8
private val TrayShape = RoundedCornerShape(topStart = Radius.card, topEnd = Radius.card)
private val TrayTuck = 14.dp
private val WideBreakpoint = 600.dp
private val BodyMaxHeight = 380.dp
private val FocusRing = 4.dp

/** Widens the clip bounds by [inset] on each side without changing layout, so a focus ring drawn outside a field isn't cut off. */
private fun Modifier.bleed(inset: Dp) = layout { measurable, constraints ->
    val px = inset.roundToPx()
    val placeable = measurable.measure(constraints.offset(2 * px, 2 * px))
    layout(placeable.width - 2 * px, placeable.height - 2 * px) { placeable.place(-px, -px) }
}

/** In-progress input for one request; kept across a resize between morph and tray. */
internal class RequestInput(note: String = "") {
    val note = TextFieldState(note)
    var step by mutableIntStateOf(0)
    var arguments by mutableStateOf(false)
    var noting by mutableStateOf(note.isNotEmpty())
}

/** The [RequestInput] of each open request, by request ID. */
internal class RequestInputs {
    private val inputs = HashMap<InteractionId, RequestInput>()

    fun of(request: PendingRequest) = inputs.getOrPut(request.id) {
        RequestInput((request as? PendingRequest.Takeover)?.asked?.questions?.firstOrNull()?.default?.firstOrNull().orEmpty())
    }

    fun retain(ids: Set<InteractionId>) = inputs.keys.retainAll(ids)
}

/**
 * Shows what the Agent waits on in place of the chat input: the first of `state.requests` as the [composer] itself on narrow widths, or a tray over it on wide ones.
 * [tray] forces the tray at any width, for a [composer] that can't be replaced. [notice] is shown above the morphed card, or above a forced tray.
 * With no native request, it is just [composer].
 */
@Composable
internal fun RequestComposer(
    state: ChatState,
    actions: ChatActions,
    inputs: RequestInputs,
    modifier: Modifier = Modifier,
    tray: Boolean = false,
    notice: (@Composable () -> Unit)? = null,
    composer: @Composable () -> Unit,
) {
    val requests = state.requests
    val request = requests.firstOrNull()?.takeUnless { it is PendingRequest.External }
    LaunchedEffect(requests) { inputs.retain(requests.map { it.id }.toSet()) }
    val body: @Composable (PendingRequest, Boolean) -> Unit = { current, wide ->
        val child = state.interactionChildren[current.id]?.let { state.children[it] }
        RequestHeader(current, requests.size, from = child?.let { "From Sub-agent ${actions.agents.firstOrNull { a -> a.id == it.agentId }?.name ?: it.agentId.value}: ${it.goal.lineSequence().first()}" },
            onClose = if (current is PendingRequest.Questions) ({ actions.onAnswer(current.id, null) }) else null)
        RequestBody(current, state.answers, inputs.of(current), actions, wide, state.connecting)
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val wide = maxWidth >= WideBreakpoint
        if (tray || wide) Tray(request, notice.takeIf { tray }, composer) { body(it, wide) }
        else Morph(request, notice, composer) { body(it, false) }
    }
}

@Composable
private fun Morph(request: PendingRequest?, notice: (@Composable () -> Unit)?, composer: @Composable () -> Unit, body: @Composable (PendingRequest) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.space6)) {
        if (request != null) notice?.invoke()
        MorphCard(request, composer, body)
    }
}

@Composable
private fun MorphCard(request: PendingRequest?, composer: @Composable () -> Unit, body: @Composable (PendingRequest) -> Unit) {
    AnimatedContent(request, Modifier.fillMaxWidth(), contentKey = { it?.id }, contentAlignment = Alignment.BottomCenter, transitionSpec = {
        (fadeIn(tween(Motion.enter, delayMillis = Motion.immediate)) + scaleIn(Motion.appearSpring(), initialScale = 0.96f))
            .togetherWith(fadeOut(tween(Motion.immediate)))
            .using(SizeTransform(clip = false) { _, _ -> Motion.resizeSpring() })
    }) { current ->
        if (current == null) composer()
        else Column(
            Modifier.fillMaxWidth().clip(ComposerShape).background(color(fieldColor), ComposerShape)
                .border(1.dp, current.tone().copy(alpha = 0.55f), ComposerShape).padding(horizontal = Spacing.space18, vertical = Spacing.space14),
            verticalArrangement = Arrangement.spacedBy(Spacing.space12),
        ) {
            body(current)
        }
    }
}

@Composable
private fun Tray(request: PendingRequest?, notice: (@Composable () -> Unit)?, composer: @Composable () -> Unit, body: @Composable (PendingRequest) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        if (request != null) notice?.let { Box(Modifier.padding(bottom = Spacing.space6)) { it() } }
        AnimatedVisibility(
            request != null,
            enter = expandVertically(Motion.resizeSpring(), expandFrom = Alignment.Bottom) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(),
        ) {
            var shown by remember { mutableStateOf(request) }
            request?.let { shown = it }
            shown?.let { current ->
                // A tab rising out of the input, edged in the request's tone; its bottom tucks under the input.
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = Spacing.space12).clip(TrayShape).background(color(panelColor))
                        .border(1.dp, current.tone().copy(alpha = 0.45f), TrayShape)
                        .padding(start = Spacing.space18, end = Spacing.space18, top = Spacing.space16, bottom = Spacing.space16 + TrayTuck),
                    verticalArrangement = Arrangement.spacedBy(Spacing.space14),
                ) {
                    body(current)
                }
            }
        }
        // Lifts over the tray's bottom edge so the two read as one object.
        val lift by animateDpAsState(if (request != null) TrayTuck else 0.dp)
        Box(Modifier.layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val up = lift.roundToPx()
            layout(placeable.width, placeable.height - up) { placeable.place(0, -up) }
        }) { composer() }
    }
}

@Composable
private fun PendingRequest.tone(): Color = when (this) {
    is PendingRequest.Approval -> when (event.risk) {
        Risk.High -> color(destructiveColor)
        Risk.Medium -> color(warningColor)
        Risk.Low -> color(accentColor)
    }
    else -> color(accentColor)
}

private fun PendingRequest.icon(): ImageVector = when (this) {
    is PendingRequest.Approval -> Lucide.ShieldAlert
    is PendingRequest.Takeover -> Lucide.Hand
    is PendingRequest.Connect -> Lucide.Plug
    else -> Lucide.MessageCircleQuestionMark
}

private fun PendingRequest.title(): String = when (this) {
    is PendingRequest.Approval -> if (event.isShell()) "Run this command?" else if (event.toolCallName == WORKFLOW_APPROVAL) "Continue the Workflow?"
        else "Allow ${event.identity?.localId ?: event.toolCallName}?"
    is PendingRequest.Questions -> asked.title ?: "Questions for you"
    is PendingRequest.Takeover -> "Your turn"
    is PendingRequest.Connect -> "Connect ${asked.server}"
    is PendingRequest.External -> ""
}

private fun PendingRequest.detail(): String? = when (this) {
    // The card shows the preview itself, so only why it asks stays here.
    is PendingRequest.Approval -> event.preview.let { p -> if (p == null) event.reason else event.reason?.removeSuffix(p.text())?.trim()?.ifEmpty { null } }
    is PendingRequest.Takeover -> reason ?: asked.title
    is PendingRequest.Connect -> asked.site?.let { "Signs in at $it" }
    else -> null
}

private fun PendingInteraction.Approval.isShell() = identity?.let { it.instance.pluginId == "kinuvo.exec" && it.localId == "shell" } ?: (toolCallName == "shell")

@Composable
private fun RequestHeader(request: PendingRequest, count: Int, from: String? = null, onClose: (() -> Unit)?) {
    val tone = request.tone()
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.space10)) {
        Box(Modifier.size(30.dp).background(tone.copy(alpha = 0.14f), CircleShape), contentAlignment = Alignment.Center) { Icon(request.icon(), Modifier.size(16.dp), tint = tone) }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.space8)) {
                Text(request.title(), Modifier.weight(1f, fill = false), fontWeight = FontWeight.Normal, singleLine = true, overflow = TextOverflow.Ellipsis)
                if (request is PendingRequest.Approval && request.event.toolCallName != WORKFLOW_APPROVAL) Pill("${request.event.risk.name} risk", tone = when (request.event.risk) { Risk.Low -> Tone.Neutral; Risk.Medium -> Tone.Warning; Risk.High -> Tone.Danger })
                if (count > 1) Text("1 of $count", style = TextStyles.caption, color = color(mutedColor), singleLine = true)
            }
            from?.let { Text(it, style = TextStyles.caption, color = color(mutedColor), singleLine = true, overflow = TextOverflow.Ellipsis) }
            request.detail()?.let { Text(it, style = TextStyles.caption, color = color(mutedColor), maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        if (onClose != null) IconButton(onClick = onClose, style = ButtonStyle.Ghost, shape = CircleShape, contentColor = color(mutedColor), modifier = Modifier.size(32.dp)) {
            Icon(Lucide.X, Modifier.size(18.dp), contentDescription = "Dismiss")
        }
    }
}

@Composable
private fun RequestBody(request: PendingRequest, drafts: Map<InteractionId, Map<String, List<String>>>, input: RequestInput, actions: ChatActions, wide: Boolean,
    connecting: Map<InteractionId, ConnectState> = emptyMap()) {
    when (request) {
        is PendingRequest.Connect -> ConnectBody(request.asked, connecting[request.asked.id], wide, actions)
        is PendingRequest.Approval -> ApprovalBody(request.event, input, wide) { actions.onDecision(request.id, it) }
        is PendingRequest.Questions -> QuestionsBody(request.asked, drafts, input, wide, actions)
        is PendingRequest.Takeover -> TakeoverBody(request.asked, input, wide, actions)
        is PendingRequest.External -> Unit
    }
}

/** Signs in to an MCP server with the app's own browser sign-in, which comes back by itself; pasting is the fallback. */
@Composable
private fun ConnectBody(asked: PendingInteraction.Connect, state: ConnectState?, wide: Boolean, actions: ChatActions) {
    val uri = LocalUriHandler.current
    val paste = rememberTextFieldState()
    val url = when (state) { is ConnectState.SigningIn -> state.url; is ConnectState.AwaitingPaste -> state.url; is ConnectState.Failed -> state.url; null -> null }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.space10)) {
        when (state) {
            null -> Text(asked.reason ?: "Sign in so I can use ${asked.server}'s tools. It opens in a browser and comes back here.",
                style = TextStyles.secondary, color = color(mutedColor))
            is ConnectState.SigningIn -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.space10)) {
                Spinner(); Text("Finish signing in to ${asked.server} in the browser…", Modifier.weight(1f), style = TextStyles.secondary, color = color(mutedColor))
            }
            is ConnectState.AwaitingPaste -> {
                Text("The browser didn't come back. Copy the address of the page it ended on and paste it here.", style = TextStyles.secondary, color = color(mutedColor))
                Input(paste, "Address the browser ended on")
            }
            is ConnectState.Failed -> Text(state.message, style = TextStyles.secondary, color = color(destructiveColor))
        }
        Actions(wide,
            primary = {
                when (state) {
                    null, is ConnectState.Failed -> Button(onClick = { actions.onConnect(asked) }, modifier = it, style = ButtonStyle.Primary) {
                        Icon(Lucide.ExternalLink, Modifier.size(15.dp)); Text(if (state == null) "Sign in" else "Try again")
                    }
                    is ConnectState.AwaitingPaste -> Button(onClick = { actions.onCompleteConnect(asked, paste.text.toString()) }, modifier = it,
                        enabled = paste.text.isNotBlank(), style = ButtonStyle.Primary) { Text("Finish sign-in") }
                    is ConnectState.SigningIn -> Button(onClick = { runCatching { uri.openUri(state.url) } }, modifier = it, style = ButtonStyle.Outlined) { Text("Open the page again") }
                }
            },
            others = {
                if (state is ConnectState.AwaitingPaste && url != null) Button(onClick = { runCatching { uri.openUri(url) } }, modifier = it, style = ButtonStyle.Ghost) { Text("Open the page again") }
                Button(onClick = { actions.onSkipConnect(asked) }, modifier = it, style = ButtonStyle.Ghost, contentColor = color(mutedColor)) { Text("Not now") }
            })
    }
}

/** Primary action first and every button full width when stacked; one row aligned right with the primary last when [wide]. */
@Composable
internal fun Actions(wide: Boolean, primary: @Composable (Modifier) -> Unit, others: @Composable (Modifier) -> Unit) {
    if (wide) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.space8, Alignment.End), verticalArrangement = Arrangement.spacedBy(Spacing.space8)) {
        others(Modifier)
        primary(Modifier)
    } else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.space8)) {
        primary(Modifier.fillMaxWidth())
        others(Modifier.fillMaxWidth())
    }
}

@Composable
internal fun CommandBox(text: String, maxLines: Int) {
    var expanded by remember(text) { mutableStateOf(false) }
    var cut by remember(text) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.menu)).background(color(codeColor))) {
        BasicText(text, Modifier.fillMaxWidth().then(if (expanded) Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()) else Modifier).padding(horizontal = Spacing.space12, vertical = 9.dp),
            style = MonoStyle.copy(color = color(onCodeColor)), maxLines = if (expanded) Int.MAX_VALUE else maxLines, overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!expanded) cut = it.hasVisualOverflow })
        // Nobody should allow a command without knowing there is more of it.
        if (cut) Text(if (expanded) "Show less" else "Show the whole command", Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }
            .padding(horizontal = Spacing.space12, vertical = Spacing.space10), style = TextStyles.caption, fontWeight = FontWeight.SemiBold, color = color(onCodeColor))
    }
}

@Composable
private fun ApprovalBody(event: PendingInteraction.Approval, input: RequestInput, wide: Boolean, onDecision: (ApprovalDecision) -> Unit) {
    val identity = event.identity
    val always = event.trustHint?.let { if (identity?.instance?.pluginId == "kinuvo.computer" && identity.localId == "computer_act") "Always allow in $it" else "Always allow `$it …`" } ?: "Always allow"
    val deny = { onDecision(ApprovalDecision.Deny(input.note.text.toString())) }
    val allow = { onDecision(ApprovalDecision.AllowOnce) }
    val more = if (event.trustable) listOf("Allow for this Session" to { onDecision(ApprovalDecision.AllowForSession) }, always to { onDecision(ApprovalDecision.AlwaysAllow) }) else emptyList()
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.space10)) {
        event.preview?.let { ChangePreviewView(it) }
        val command = if (event.isShell()) commandOf(event.args) else null
        if (command != null) {
            CommandBox("$ $command", maxLines = 8)
        }
        val json = prettyJson(event.args)
        // Without a command or preview to show, the arguments are what's being approved; otherwise they and the tool's ID are details.
        // Without a command or preview, the arguments are what's being approved, so they show; Details adds the tool's ID and the rest.
        val shownByDefault = command == null && event.preview == null
        if (shownByDefault) CodeBlock(json, language = "Arguments", maxLines = if (input.arguments) Int.MAX_VALUE else ArgumentLines)
        if (input.arguments) {
            identity?.let { Text("${it.instance.pluginId} › ${it.instance.instanceId} › ${it.localId}", style = TextStyles.caption, color = color(mutedColor), singleLine = true, overflow = TextOverflow.Ellipsis) }
            if (!shownByDefault) CodeBlock(json, language = "Arguments")
        }
        if (input.noting) Column(verticalArrangement = Arrangement.spacedBy(Spacing.space6)) {
            Text("Note for the Agent, sent with Deny", style = TextStyles.caption, color = color(mutedColor))
            Input(input.note, "What to do instead", capitalize = true)
        }
        val toggle = if (identity != null || !shownByDefault || json.lines().size > ArgumentLines) "Details" else null
        val quiet: @Composable () -> Unit = {
            if (!input.noting) QuietAction(Lucide.Pencil, "Add note") { input.noting = true }
            toggle?.let { QuietAction(if (input.arguments) Lucide.ChevronUp else Lucide.ChevronDown, it) { input.arguments = !input.arguments } }
        }
        // Writing a note means denying, so Deny takes the emphasis then.
        val denyButton: @Composable (Modifier) -> Unit = { m ->
            // Same shape either way; filled red once a note makes it the answer.
            if (input.noting) Button(onClick = deny, modifier = m.clip(Theme[shapes][buttonShape]).background(color(destructiveColor)), style = ButtonStyle.Ghost, contentColor = color(backgroundColor)) { Text("Deny") }
            else Button(onClick = deny, modifier = m, style = ButtonStyle.Outlined, contentColor = color(destructiveColor)) { Text("Deny") }
        }
        if (wide) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.space8)) {
            quiet()
            Spacer(Modifier.weight(1f))
            denyButton(Modifier)
            SplitButton("Allow once", allow, more, primary = !input.noting)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.space8)) {
                denyButton(Modifier.weight(1f))
                SplitButton("Allow once", allow, more, Modifier.weight(1f), primary = !input.noting, stretch = true)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.space8, Alignment.CenterHorizontally)) { quiet() }
        }
    }
}

/** A small muted text button, e.g. Add note or Details. */
@Composable
private fun QuietAction(icon: ImageVector, label: String, onClick: () -> Unit) =
    Button(onClick = onClick, modifier = Modifier.heightIn(min = 40.dp), style = ButtonStyle.Ghost, buttonSize = ButtonSize.Small, contentColor = color(mutedColor)) {
        Icon(icon, Modifier.size(14.dp))
        Text(label, style = TextStyles.label, singleLine = true)
    }

/** [label] as the main action, with [more] choices behind a chevron joined to it; just a button without them. */
@Composable
private fun SplitButton(label: String, onClick: () -> Unit, more: List<Pair<String, () -> Unit>>, modifier: Modifier = Modifier, primary: Boolean = true, stretch: Boolean = false) {
    val style = if (primary) ButtonStyle.Primary else ButtonStyle.Outlined
    if (more.isEmpty()) return Button(onClick = onClick, modifier = modifier, style = style) { Text(label, singleLine = true) }
    val r = if (LocalInteractionMode.current == InteractionMode.Touch) Radius.touchButton else Radius.button
    var open by remember { mutableStateOf(false) }
    Row(modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
        Button(onClick = onClick, modifier = (if (stretch) Modifier.weight(1f) else Modifier).fillMaxHeight(), style = style, shape = RoundedCornerShape(topStart = r, bottomStart = r)) { Text(label, singleLine = true) }
        DropdownMenu(expanded = open, onExpandedChange = { open = it }, panel = {
            DropdownMenuPanel {
                more.forEach { (option, choose) ->
                    DropdownMenuItem(onClick = { open = false; choose() }) { Text(option, singleLine = true, overflow = TextOverflow.Ellipsis) }
                }
            }
        }) {
            IconButton(onClick = { open = true }, modifier = Modifier.fillMaxHeight().widthIn(min = 40.dp), style = style, shape = RoundedCornerShape(topEnd = r, bottomEnd = r)) {
                Icon(Lucide.ChevronDown, Modifier.size(16.dp), contentDescription = "More ways to allow")
            }
        }
    }
}

@Composable
private fun QuestionsBody(asked: PendingInteraction.Questions, drafts: Map<InteractionId, Map<String, List<String>>>, input: RequestInput, wide: Boolean, actions: ChatActions) {
    val answers = asked.questions.associate { it.id to it.default } + drafts[asked.id].orEmpty()
    fun ready(q: Question) = !q.required || answers[q.id].orEmpty().any(String::isNotBlank)
    val stepped = !wide && asked.questions.size > 1
    val step = input.step.coerceIn(0, maxOf(asked.questions.lastIndex, 0))
    val last = !stepped || step == asked.questions.lastIndex
    val shown = if (stepped) listOf(asked.questions[step]) else asked.questions
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.space12)) {
        if (stepped) Column(verticalArrangement = Arrangement.spacedBy(Spacing.space6)) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.space6)) {
                asked.questions.indices.forEach { i -> Box(Modifier.height(4.dp).weight(1f).clip(CircleShape).background(if (i <= step) color(accentColor) else color(borderColor))) }
            }
            Text("Question ${step + 1} of ${asked.questions.size}", style = TextStyles.caption, color = color(mutedColor))
        }
        Column(Modifier.bleed(FocusRing).heightIn(max = BodyMaxHeight).verticalScroll(rememberScrollState()).padding(FocusRing), verticalArrangement = Arrangement.spacedBy(Spacing.space12)) {
            shown.forEach { q -> key(asked.id, q.id) { QuestionField(q, answers[q.id].orEmpty()) { actions.onEditAnswer(asked.id, q.id, it) } } }
        }
        Actions(wide,
            primary = {
                Button(onClick = { if (last) actions.onAnswer(asked.id, answers) else input.step = step + 1 }, modifier = it, enabled = if (last) asked.questions.all(::ready) else ready(asked.questions[step]), style = ButtonStyle.Primary) {
                    Text(if (asked.questions.isEmpty()) "Check again" else if (last) "Send" else "Next")
                }
            },
            others = {
                if (stepped && step > 0) Button(onClick = { input.step = step - 1 }, modifier = it, style = ButtonStyle.Ghost, contentColor = color(mutedColor)) { Text("Back") }
                val current = asked.questions.getOrNull(step)
                if (stepped && current != null && !current.required) {
                    val skipped = answers + (current.id to emptyList())
                    Button(onClick = {
                        actions.onEditAnswer(asked.id, current.id, emptyList())
                        if (last) actions.onAnswer(asked.id, skipped) else input.step = step + 1
                    }, modifier = it, enabled = !last || asked.questions.all { q -> q == current || ready(q) }, style = ButtonStyle.Ghost, contentColor = color(mutedColor)) { Text("Skip question") }
                }
            })
    }
}

@Composable
private fun TakeoverBody(asked: PendingInteraction.Questions, input: RequestInput, wide: Boolean, actions: ChatActions) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.space10)) {
        Text("Do this step yourself in Live view, then hand back there. Sending a note or skipping doesn't hand it back.", style = TextStyles.caption, color = color(mutedColor))
        Actions(wide,
            primary = { Button(onClick = { asked.screen?.let { actions.onScreen(it, asked.title) } ?: actions.onWatch() }, modifier = it, style = ButtonStyle.Primary) { Text("Open Live view") } },
            others = { Button(onClick = { actions.onAnswer(asked.id, null) }, modifier = it, style = ButtonStyle.Ghost, contentColor = color(mutedColor)) { Text("Skip") } })
        val question = asked.questions.firstOrNull()
        val text = input.note.text.toString()
        Input(input.note, "Add a note for the agent", capitalize = true, trailing = {
            Button(onClick = { actions.onAnswer(asked.id, mapOf((question?.id ?: "note") to listOfNotNull(text.takeIf(String::isNotBlank)))) }, enabled = question?.required != true || text.isNotBlank(),
                style = ButtonStyle.Ghost, contentColor = color(accentColor)) { Text("Send") }
        })
    }
}
