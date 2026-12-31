package kinuvo.ui.settings

import kinuvo.ui.design.HeaderButton
import kinuvo.app.agent.*
import kinuvo.app.settings.*
import kinuvo.ui.agent.*
import kinuvo.app.navigation.*

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.*
import com.composables.ui.components.*
import com.composables.ui.theme.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.device.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.agent.AgentId
import kinuvo.ui.design.*
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun ReadinessTone.ui() = when (this) {
    ReadinessTone.Ready -> Tone.Success
    ReadinessTone.Neutral -> Tone.Neutral
    ReadinessTone.Warning -> Tone.Warning
    ReadinessTone.Danger -> Tone.Danger
}

@Composable
internal fun ReadinessPill(r: Readiness, checking: Boolean = false) =
    Pill(if (checking) "Checking…" else r.pill, tone = if (checking) Tone.Neutral else r.tone.ui(), loading = checking)

/** A harness's pill and what's wrong, with the actions that can fix it here. */
@Composable
internal fun ReadinessNote(r: Readiness, checking: Boolean, onAction: (ReadinessAction) -> Unit, actions: List<ReadinessAction> = r.actions) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.space8)) {
        ReadinessPill(r, checking)
        r.message?.let { Text(it, style = TextStyles.secondary, color = color(mutedColor)) }
        if (actions.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(Spacing.space8)) {
            actions.forEach { a ->
                when (a) {
                    ReadinessAction.CheckAgain -> ActionButton(Lucide.RefreshCw, "Check again", { onAction(a) }, enabled = !checking)
                    ReadinessAction.Edit -> ActionButton(Lucide.Pencil, "Edit", { onAction(a) })
                    ReadinessAction.Remove -> ActionButton(Lucide.Trash2, "Remove Agent", { onAction(a) }, destructive = true)
                }
            }
        }
    }
}

/** Server › Harnesses: Kinuvo itself, then each ACP command and linked Server, opening their details and forms. */
@Composable
internal fun HarnessesPane(p: Pane) {
    val route = p.ui.route
    val h = p.ui.state.harnesses
    val status = h.connections?.firstOrNull { it.config.id == route.item }
    when {
        route.item == LinkItem -> LinkPane(p)
        route.item == ShareItem -> SharePane(p)
        route.editing -> p.ui.state.native?.let { NativeFormPane(it, p) } ?: p.ui.state.acp?.let { AcpFormPane(it, p) } ?: PaneLoading()
        route.item != null -> if (status != null) HarnessDetail(status, p) else if (h.catalog == null) PaneLoading() else DetailPane(p.back, "Not found") {}
        else -> HarnessList(p)
    }
}

/** What kind of harness it is, unless its name already says so. */
private val HarnessConnectionStatus.typeName get() =
    (when (kind) { ExecutionKind.Acp -> "ACP command"; ExecutionKind.ClaudeCode, ExecutionKind.Codex -> kind.cliName; else -> "Kinuvo Server" }).takeIf { it != config.name }

@Composable
private fun HarnessList(p: Pane) {
    val h = p.ui.state.harnesses
    val server = p.ui.serverName
    val acp = p.ui.capabilities.offers(Integration.Harness, "acp")
    val claude = p.ui.capabilities.offers(Integration.Harness, "claude-code")
    val codex = p.ui.capabilities.offers(Integration.Harness, "codex")
    val remote = p.ui.capabilities.offers(Integration.Harness, "remote")
    DetailPane(p.back, SettingsSection.Harnesses.title, error = p.ui.error,
        info = "A harness is what runs an Agent. Kinuvo has its own. You can also use Claude Code, Codex or another one you already have on $server, like Gemini CLI.") {
        val catalog = h.catalog ?: return@DetailPane Box(Modifier.fillMaxWidth().padding(Spacing.space24), contentAlignment = Alignment.Center) { Spinner() }
        RowGroup {
            GroupRow("Kinuvo", subtitle = "Built in · ${agentCount(p.ui.agents.count { !it.external })}", leading = { LogoTile(Lucide.Sparkles, color(accentColor)) })
            catalog.connections.forEach { c ->
                val r = readiness(c, server)
                GroupRow(c.config.name, { p.go(p.ui.route.copy(item = c.config.id, editing = false)) },
                    listOfNotNull(c.typeName, c.config.host, agentCount(catalog.agents.count { it.connectionId == c.config.id })).joinToString(" · "), titleLines = 2,
                    leading = { HarnessLogo(c.kind, c.config.connection) }, badges = { ReadinessPill(r, c.config.id in h.checking) })
            }
        }
        RowGroup("Add a harness") {
            if (claude) AddRow("Claude Code", "Uses the Claude Code sign-in on $server", { HarnessLogo(ExecutionKind.ClaudeCode) }) { p.go(p.ui.route.copy(item = ClaudeCodeItem, editing = true)) }
            if (codex) AddRow("Codex", "Uses the Codex sign-in on $server", { HarnessLogo(ExecutionKind.Codex) }) { p.go(p.ui.route.copy(item = CodexItem, editing = true)) }
            AddRow("ACP command", if (acp) "Gemini CLI or another ACP agent on $server" else "Needs a computer Server; $server can't run them", { HarnessLogo(ExecutionKind.Acp) }, acp) {
                p.go(p.ui.route.copy(item = null, editing = true))
            }
        }
        RowGroup("Other Kinuvo Servers") {
            GroupRow("Link a Kinuvo Server", { p.go(p.ui.route.copy(item = LinkItem, editing = true)) }, leading = { LogoTile(Lucide.Link) }, enabled = remote,
                subtitle = if (remote) "Use Agents another Server shares" else "Not available on $server")
            GroupRow("Share Agents", { p.go(p.ui.route.copy(item = ShareItem, editing = true)) }, leading = { LogoTile(Lucide.Share2) }, enabled = remote,
                subtitle = if (remote) "Let another Server use these Agents" else null)
        }
    }
}

@Composable
private fun AddRow(name: String, subtitle: String, logo: @Composable () -> Unit, enabled: Boolean = true, onClick: () -> Unit) =
    GroupRow(name, onClick, subtitle, leading = logo, enabled = enabled, chevron = false) { Icon(Lucide.Plus, Modifier.size(18.dp), tint = color(mutedColor), contentDescription = "Add") }

@Composable
private fun HarnessDetail(c: HarnessConnectionStatus, p: Pane) {
    val h = p.ui.state.harnesses
    val server = p.ui.serverName
    val agents = h.catalog?.agents.orEmpty().filter { it.connectionId == c.config.id && !it.archived }
    val r = readiness(c, server)
    DetailPane(p.back, c.config.name, error = p.ui.error,
        trailing = { if (c.kind.local) HeaderButton(Lucide.Pencil, "Edit", { p.go(p.ui.route.copy(editing = true)) }) }) {
        val probe = h.probes[c.config.id]
        val checking = c.config.id in h.checking
        RowGroup {
            GroupBox {
                HarnessHeading({ HarnessLogo(c.kind, c.config.connection, 44.dp) },
                    listOfNotNull(probe?.title, probe?.version).joinToString(" ").ifBlank { c.config.name }, c.config.host ?: server) { ReadinessPill(r, checking) }
                r.message?.takeUnless { probe?.authenticated == false }?.let { Text(it, style = TextStyles.secondary, color = color(mutedColor)) }
                probe?.let { SignInLines(it, c.config.name, c.config.host ?: server) }
            }
            ActionRow("Check again", Lucide.RefreshCw, { p.actions.onCheckHarness(c.config.id) }, enabled = !checking)
        }
        DetailGroup("Runs") {
            DetailRow("On") { Text(c.config.host ?: server) }
            NativeForm.of(c).takeIf { c.kind.cli }?.let { cli ->
                DetailRow("Command") { Text(cli.executable, style = MonoStyle) }
                cli.model.takeIf { it.isNotEmpty() }?.let { DetailRow("Model") { Text(h.probes[c.config.id]?.models?.firstOrNull { m -> m.id == it }?.name ?: it) } }
            }
            (c.config.connection as? ExecutionConnection.Acp)?.let { acp ->
                DetailRow("Command") { Text(acp.command.first(), style = MonoStyle) }
                acp.command.drop(1).forEachIndexed { i, arg -> DetailRow(if (i == 0) "Arguments" else "") { Text(arg, style = MonoStyle) } }
            }
            DetailRow("Agents") { Text(agents.joinToString { it.name }.ifEmpty { "None yet" }) }
        }
        Text(if (c.kind.cli) "${c.config.name} runs on ${c.config.host ?: server}, in each Agent's working folder. Kinuvo's Risk tolerance and Trust rules decide each tool call it makes; its own settings, hooks and plugins aren't used${if (c.kind == ExecutionKind.Codex) " (a project's .codex settings are)" else ""}, and its sign-in stays on ${c.config.host ?: server}."
            else if (c.kind == ExecutionKind.Acp) "${c.config.name} keeps its own instructions, Memory, Skills, tools and sign-in on ${c.config.host ?: server}. Kinuvo starts it there, in each Agent's working folder."
            else "Its Agents run on ${c.config.name}, with that Server's settings. Add them from New Agent.", style = TextStyles.secondary, color = color(mutedColor))
        RowGroup {
            ConfirmRow("Delete", Lucide.Trash2, "Delete ${c.config.name}?", { p.actions.onRemoveHarness(c.config.id) }, enabled = agents.isEmpty(),
                detail = "Kinuvo stops offering it as a way to run Agents.")
        }
        if (agents.isNotEmpty()) Text("Used by ${agents.joinToString { it.name }}. Remove those Agents first.", style = TextStyles.secondary, color = color(mutedColor))
    }
}

/** A harness's logo, name and version, and the machine it runs on. */
@Composable
private fun HarnessHeading(logo: @Composable () -> Unit, title: String, host: String, pill: @Composable () -> Unit) =
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.space12)) {
        logo()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.space2)) {
            Text(title)
            Text("On $host", style = TextStyles.secondary, color = color(mutedColor))
        }
        pill()
    }

/** How a harness a check found signed out can be signed in to, on its own machine. */
@Composable
private fun SignInLines(probe: ExecutionProbe, harness: String, host: String) {
    if (probe.authenticated == false) Text("$harness on $host isn't signed in.", style = TextStyles.secondary, color = color(mutedColor))
    authMethods(probe).takeIf { it.isNotEmpty() }?.let { methods ->
        Text("Sign in with ${methods.joinToString(" or ")} in $harness on $host, then check again.", style = TextStyles.secondary, color = color(mutedColor))
    }
}

/** The names of the probe's sign-in methods, as the harness reports them. */
private fun authMethods(probe: ExecutionProbe): List<String> = (probe.authMethods as? JsonArray).orEmpty().mapNotNull { m ->
    ((m as? JsonObject)?.get("name") as? JsonPrimitive)?.content
}

@Composable
private fun AcpFormPane(form: AcpForm, p: Pane) {
    val connections = p.ui.state.harnesses.connections.orEmpty()
    val server = p.ui.serverName
    val host = connections.firstOrNull { it.config.id == form.id }?.config?.host ?: server
    val key = form.id ?: "new"
    val problems = form.problems(connections)
    DetailPane(p.back, if (form.id == null) "Add ACP command" else "Edit ${form.name}", error = p.ui.error,
        trailing = { FormActions("Save", form.saveable(connections) && !form.checking, p.ui.state.saved, onSave = p.actions.onSaveAcp, onCancel = p.cancel, dirty = formChanged(listOf(form.name, form.command, form.args, form.environment), p.ui.state.saved)) }) {
        RowGroup {
            FieldRow("Name", error = form.nameProblem(connections).takeIf { form.name.isNotBlank() }) { Input(draftField(AgentId(key), "name", form.name) { v -> p.actions.onEditAcp { it.copy(name = v) } }, "Gemini CLI", capitalize = true) }
            FieldRow("Command", "A command on $host's PATH, or an absolute path. Kinuvo runs it as is, never through a shell.", form.commandProblem().takeIf { form.command.isNotBlank() }) {
                Input(draftField(AgentId(key), "command", form.command) { v -> p.actions.onEditAcp { it.copy(command = v) } }, "gemini", capitalize = false)
            }
            FieldRow("Arguments", "One per row, passed exactly as written.") {
                TextArea(draftField(AgentId(key), "args", form.args.joinToString("\n")) { v -> p.actions.onEditAcp { it.copy(args = v.split("\n")) } }, "Optional", lines = 2, mono = true)
            }
        }
        Text("Runs on $host. Use an ACP adapter already installed there, e.g. gemini --experimental-acp.", Modifier.padding(horizontal = Spacing.space6), style = TextStyles.caption, color = color(mutedColor))
        RowGroup("Environment") {
            form.environment.forEachIndexed { index, row ->
                GroupBox {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.space8), verticalAlignment = Alignment.CenterVertically) {
                        Input(draftField(AgentId(key), "env-key-$index", row.first) { v -> p.actions.onEditAcp { f -> f.copy(environment = f.environment.toMutableList().apply { set(index, v to row.second) }) } }, "KEY", Modifier.weight(1f))
                        Input(draftField(AgentId(key), "env-value-$index", row.second) { v -> p.actions.onEditAcp { f -> f.copy(environment = f.environment.toMutableList().apply { set(index, row.first to v) }) } }, "Value", Modifier.weight(1f))
                        FieldButton(Lucide.Trash2, "Remove variable", { p.actions.onEditAcp { f -> f.copy(environment = f.environment.filterIndexed { i, _ -> i != index }) } })
                    }
                }
            }
            ActionRow("Add variable", Lucide.Plus, { p.actions.onEditAcp { it.copy(environment = it.environment + ("" to "")) } },
                subtitle = "Added to the command on $host; values are stored on the Server".takeIf { form.environment.isEmpty() })
        }
        if (form.codex) Text("For a separate Codex account, set CODEX_HOME to an absolute folder on $host, e.g. /Users/you/.codex-work. Sign in with Codex using that folder on $host, then check again.",
            Modifier.padding(horizontal = Spacing.space6), style = TextStyles.caption, color = color(mutedColor))
        form.environmentProblems().forEach { FieldError(it) }
        val probe = form.probe?.takeIf { form.checked }
        RowGroup("Check") {
            GroupBox {
                if (probe == null) Text(if (form.checking) "Checking on $host…" else "Check the command on $host before saving. Checking starts it and closes it; it doesn't start a Session.",
                    style = TextStyles.secondary, color = color(mutedColor))
                else {
                    listOfNotNull(probe.title, probe.version).joinToString(" ").takeIf { it.isNotBlank() }?.let { Text(it) }
                    SignInLines(probe, form.name.ifBlank { probe.title ?: "The harness" }, host)
                    val r = readiness(probe.readiness.state(), form.name.ifBlank { probe.title ?: "The harness" }, host, command = form.command.trim())
                    // The sign-in lines above already say what to do.
                    ReadinessNote(if (probe.authenticated == false) r.copy(message = null) else r, form.checking, {}, emptyList())
                }
            }
            ActionRow(if (form.checking) "Checking…" else if (probe == null) "Check" else "Check again", Lucide.PlugZap, p.actions.onCheckAcp, enabled = problems.isEmpty() && !form.checking,
                subtitle = "Fix the fields above first".takeIf { problems.isNotEmpty() })
        }
        if (probe != null && !form.saveable(connections) && problems.isEmpty()) Text("Fix what the check found before saving.", Modifier.padding(horizontal = Spacing.space6), style = TextStyles.caption, color = color(mutedColor))
    }
}

@Composable
private fun NativeFormPane(form: NativeForm, p: Pane) {
    val connections = p.ui.state.harnesses.connections.orEmpty()
    val host = connections.firstOrNull { it.config.id == form.id }?.config?.host ?: p.ui.serverName
    val key = form.id ?: "new-${form.kind.cliCommand}"
    val adding = form.id == null
    val saveable = form.saveable(connections) && !form.checking
    val changed = formChanged(listOf(form.name, form.executable, form.model), p.ui.state.saved)
    if (adding) TrackSettingsEdits(changed)
    DetailPane(p.back, if (adding) "Add ${form.kind.cliName}" else "Edit ${form.name}", error = p.ui.error,
        trailing = { if (!adding) FormActions("Save", saveable, p.ui.state.saved, onSave = p.actions.onSaveNative, onCancel = p.cancel, dirty = changed) }) {
        NativeStatus(form, host, form.commandProblem() == null, p.actions.onCheckNative)
        ModelChoices(form, AgentId(key), p.actions.onEditNative)
        // A command that can't be found is fixed here, so it opens by itself.
        val lost = form.checked && form.probe?.readiness?.reasonCode == "not_found"
        key(lost) {
            AdvancedGroup(summary = "Name and command", initiallyOpen = lost || form.nameProblem(connections) != null || form.commandProblem() != null) {
                FieldRow("Name", error = form.nameProblem(connections)) { Input(draftField(AgentId(key), "name", form.name) { v -> p.actions.onEditNative { it.copy(name = v) } }, form.kind.cliName, capitalize = true) }
                FieldRow("Command", "The ${form.kind.cliCommand} command on $host's PATH, or an absolute path. Kinuvo runs it as is, never through a shell.", form.commandProblem()) {
                    Input(draftField(AgentId(key), "executable", form.executable) { v -> p.actions.onEditNative { it.copy(executable = v) } }, form.kind.cliCommand, capitalize = false)
                }
            }
        }
        if (adding) Button(onClick = p.actions.onSaveNative, modifier = Modifier.fillMaxWidth(), enabled = saveable, style = ButtonStyle.Primary) { Text("Add ${form.kind.cliName}") }
        Text("Your Risk tolerance and Trust rules decide every tool call. ${form.kind.cliName}'s own settings, hooks, plugins and Skills aren't used${if (form.kind == ExecutionKind.Codex) "; a project's .codex settings are" else ""}.",
            Modifier.padding(horizontal = Spacing.space6), style = TextStyles.caption, color = color(mutedColor))
    }
}

/** What the last check found for the CLI in [form], led by its logo, and a way to check again. */
@Composable
private fun NativeStatus(form: NativeForm, host: String, valid: Boolean, onCheck: () -> Unit) {
    val probe = form.probe?.takeIf { form.checked }
    val harness = form.name.ifBlank { form.kind.cliName }
    val r = probe?.let { readiness(it.readiness.state(), harness, host, command = form.executable.trim(), native = true) }
    RowGroup {
        GroupBox {
            HarnessHeading({ HarnessLogo(form.kind, size = 44.dp) }, listOfNotNull(form.kind.cliName, probe?.version).joinToString(" "), host) {
                if (r != null || form.checking) ReadinessPill(r ?: Readiness("Checking…", ReadinessTone.Neutral), form.checking)
            }
            if (!form.checking) {
                if (probe == null) Text("Check it's installed and signed in on $host. This doesn't send a prompt.", style = TextStyles.secondary, color = color(mutedColor))
                else r?.message?.let { Text(it, style = TextStyles.secondary, color = color(mutedColor)) }
            }
        }
        if (!form.checking && (probe == null || r?.tone != ReadinessTone.Ready)) ActionRow(if (probe == null) "Check" else "Check again", Lucide.RefreshCw, onCheck, enabled = valid,
            subtitle = "Fix the command below first".takeIf { !valid })
    }
}

/** The models the check listed, or a field to type one when the CLI doesn't list any. */
@Composable
private fun ModelChoices(form: NativeForm, key: AgentId, onEdit: ((NativeForm) -> NativeForm) -> Unit) {
    val model = form.model.trim()
    val listed = form.models
    var typing by rememberSaveable { mutableStateOf(false) }
    var older by rememberSaveable { mutableStateOf(false) }
    val pick = { id: String -> typing = false; onEdit { it.copy(model = id) } }
    RowGroup("Model") {
        ModelRow("Default", listed.firstOrNull { it.default }?.let { "${it.name} right now; follows ${form.kind.cliName}" } ?: "Whatever ${form.kind.cliName} picks", model.isEmpty() && !typing) { pick("") }
        if (form.checking && listed.isEmpty()) GroupRow("Finding models…", leading = { Spinner() })
        val shown = listed.filter { older || !it.older || it.id == model }
        shown.forEach { m -> ModelRow(m.name, m.description, m.id == model && !typing) { pick(m.id) } }
        if (shown.size < listed.size) ActionRow("Show ${listed.size - shown.size} older", Lucide.ChevronDown, { older = true })
        val custom = model.isNotEmpty() && listed.none { it.id == model }
        ModelRow("Another model", "Type its name".takeIf { !typing && !custom }, typing || custom) { typing = true }
        if (typing || custom) FieldRow("Model name", error = form.modelProblem()) {
            Input(draftField(key, "model", form.model) { v -> onEdit { it.copy(model = v) } }, if (form.kind == ExecutionKind.Codex) "gpt-6.2-sol" else "sonnet", capitalize = false)
        }
    }
}

@Composable
private fun ModelRow(name: String, description: String?, selected: Boolean, onClick: () -> Unit) =
    GroupRow(name, onClick, description, chevron = false, trailing = {
        if (selected) Icon(Lucide.Check, Modifier.size(18.dp), tint = color(accentColor), contentDescription = "Selected")
    })

/** Links another Kinuvo Server with a link code made there; its code stays on this Server and isn't shown again. */
@Composable
private fun LinkPane(p: Pane) {
    val form = p.ui.state.link
    val problems = form.problems(p.ui.state.harnesses.connections.orEmpty())
    DetailPane(p.back, "Link a Kinuvo Server", error = p.ui.error,
        trailing = { FormActions(if (form.linking) "Linking…" else "Link", problems.isEmpty() && !form.linking, false, onSave = p.actions.onLink, onCancel = p.cancel, dirty = formChanged(form, false)) }) {
        Text("On the other Server, open Settings › Harnesses › Share Agents, pick the Agents it shares with ${p.ui.serverName}, and copy its link code.",
            Modifier.padding(horizontal = Spacing.space6), color = color(mutedColor), style = TextStyles.secondary)
        RowGroup {
            FieldRow("Name", "What this Server calls it, e.g. Studio. Its Agents' rows say they run there.") {
                Input(draftField(AgentId("link"), "name", form.name) { v -> p.actions.onEditLink { it.copy(name = v) } }, "Studio", capitalize = true)
            }
            FieldRow("Address", "The other Server's http(s) address, or its any-network invite.") {
                Input(draftField(AgentId("link"), "url", form.url) { v -> p.actions.onEditLink { it.copy(url = v) } }, "https://studio.example.com")
            }
            if (form.invite == null) FieldRow("Link code") { Input(draftField(AgentId("link"), "token", form.token) { v -> p.actions.onEditLink { it.copy(token = v) } }, "From the other Server", secret = true) }
        }
        if (form.invite != null) Pill(if (p.ui.capabilities.canJoinLink) "Any-network invite: it carries the link code, and the Agents' messages stay encrypted."
            else "${p.ui.serverName} can't link through an any-network invite. Use the other Server's address and link code.",
            Modifier.fillMaxWidth(), tone = if (p.ui.capabilities.canJoinLink) Tone.Success else Tone.Warning, icon = if (p.ui.capabilities.canJoinLink) Lucide.ShieldCheck else Lucide.TriangleAlert)
        if (form.url.isNotBlank() || form.name.isNotBlank()) problems.forEach { Text(it, Modifier.padding(horizontal = Spacing.space6), style = TextStyles.caption, color = color(destructiveColor)) }
        if (form.cleartext) Pill("Not encrypted: the link code and Agents' messages cross the network in plain text. Use https:// or a VPN such as Tailscale where you can.",
            Modifier.fillMaxWidth(), tone = Tone.Warning, icon = Lucide.TriangleAlert)
        Text("A link code only lets ${p.ui.serverName} run the Agents it names. It can't change the other Server's settings.", Modifier.padding(horizontal = Spacing.space6), style = TextStyles.caption, color = color(mutedColor))
    }
}

/** Makes a link code another Server uses to run the picked Agents here, and nothing else. */
@Composable
private fun SharePane(p: Pane) {
    val form = p.ui.state.share
    val agents = shareable(p.ui.agents)
    LaunchedEffect(Unit) { p.actions.onLoadGrants() }
    DetailPane(p.back, "Share Agents", error = p.ui.error) {
        Text("Another Kinuvo Server can run the Agents you pick here, on ${p.ui.serverName}. It can't see or change anything else: no settings, other Agents or Sessions it didn't start.",
            Modifier.padding(horizontal = Spacing.space6), color = color(mutedColor), style = TextStyles.secondary)
        val token = form.token
        if (form.id == null) {
            RowGroup {
                FieldRow("For", "A name for this link code, e.g. the other Server's.") {
                    Input(draftField(AgentId("share"), "name", form.name) { v -> p.actions.onEditShare { it.copy(name = v) } }, "Studio", capitalize = true)
                }
            }
            RowGroup("Agents it can run") {
                agents.forEach { a ->
                    GroupRow(a.name, leading = { AgentAvatar(a, 22.dp) }, chevron = false) {
                        ToggleSwitch(a.id in form.agents, { on -> p.actions.onEditShare { it.copy(agents = if (on) it.agents + a.id else it.agents - a.id) } })
                    }
                }
            }
            RowGroup { ActionRow("Make link code", Lucide.KeyRound, p.actions.onShareAgents, enabled = form.problems().isEmpty()) }
        } else RowGroup("Link code for ${form.name}") {
            if (token != null) GroupBox {
                Text("Paste it into Link a Kinuvo Server on the other Server, with ${p.ui.serverName}'s address. It's shown only now.", style = TextStyles.secondary, color = color(mutedColor))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.space8)) {
                    Text(token, Modifier.weight(1f), style = MonoStyle, maxLines = 2)
                    CopyButton(token)
                }
            }
            GroupRow("Shares", subtitle = agents.filter { it.id in form.agents }.joinToString { it.name })
            form.id?.let { id -> AnyNetworkInvite(p, id) }
            ActionRow("Make a new code", Lucide.RefreshCw, p.actions.onShareAgents, subtitle = "The old code stops working")
            ConfirmRow("Stop sharing", Lucide.Ban, "Stop sharing with ${form.name}?", { form.id?.let(p.actions.onRevokeShare) }, "Stop",
                detail = "Its Server can no longer run these Agents.")
        }
        val grants = p.ui.state.grants
        if (grants == null) Spinner()
        else if (grants.isNotEmpty()) RowGroup("Shared now") {
            grants.forEach { g ->
                var asking by remember { mutableStateOf(false) }
                GroupRow(g.id, subtitle = g.agentIds.map { id -> p.ui.agents.firstOrNull { it.id == id }?.name ?: id }.joinToString(), icon = Lucide.Link, chevron = false) {
                    if (p.ui.capabilities.canInviteLink) Button({ p.actions.onInviteShare(g.id) }, style = ButtonStyle.Ghost, buttonSize = ButtonSize.Small) { Text("Invite") }
                    Button({ asking = true }, style = ButtonStyle.Ghost, buttonSize = ButtonSize.Small, contentColor = color(destructiveColor)) { Text("Delete") }
                }
                ConfirmPopover(asking, "Delete the link code for ${g.id}?", "The Server using it can no longer run these Agents.", "Delete", true, { asking = false }) {
                    asking = false; p.actions.onRevokeShare(g.id)
                }
            }
        }
    }
}

/** The any-network invite for link code [id]: made on request while Tailcat sharing is on, copied to the other Server once. */
@Composable
private fun AnyNetworkInvite(p: Pane, id: String) {
    val form = p.ui.state.share
    val invite = form.invite
    when {
        !p.ui.capabilities.canInviteLink -> Text("Turn on Any network sharing to link from anywhere with one invite, no address needed.",
            Modifier.padding(horizontal = Spacing.space6), style = TextStyles.caption, color = color(mutedColor))
        invite == null -> ActionRow(if (form.inviting) "Making invite…" else "Make any-network invite", Lucide.Globe, { p.actions.onInviteShare(id) },
            subtitle = "Links from any network, without an address", enabled = !form.inviting)
        else -> GroupBox {
            Text("Paste it into Link a Kinuvo Server's address on the other Server. It links one Server, until ${invite.expiresAt.take(16).replace('T', ' ')} UTC.",
                style = TextStyles.secondary, color = color(mutedColor))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.space8)) {
                Text(invite.link, Modifier.weight(1f), style = MonoStyle, maxLines = 2)
                CopyButton(invite.link)
            }
        }
    }
}

private fun agentCount(n: Int) = if (n == 1) "1 Agent" else "$n Agents"
