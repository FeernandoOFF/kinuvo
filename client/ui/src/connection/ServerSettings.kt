package kinuvo.ui.connection

import kinuvo.app.settings.ProviderSettingsForm
import kinuvo.app.connection.*
import kinuvo.app.session.*
import kinuvo.ui.settings.*
import kinuvo.ui.routine.*
import kinuvo.ui.navigation.*

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.*
import com.composables.ui.components.*
import com.composables.ui.theme.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.board.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.reflection.*
import kinuvo.protocol.secret.*
import kinuvo.ui.design.*

/** Where Tasks come from, which lists the Board shows and each list's Agent. Saved to config.yaml. */
@Composable
internal fun TasksSettingsPane(p: Pane) {
    val setup = p.ui.state.tasks ?: return ServerLoading(p, "Tasks")
    key(setup) { TasksForm(setup, p) }
}

/** How a list appears on the Board: hidden, shown without an Agent, or assigned to one. */
private sealed interface ListUse {
    data object Hidden : ListUse
    data object Unassigned : ListUse
    data class Agent(val agent: AgentInfo) : ListUse
}

@Composable
private fun TasksForm(setup: TasksSetup, p: Pane) {
    val s = setup.settings
    val initialForm = remember { ProviderSettingsForm(setup) }
    var form by remember { mutableStateOf(initialForm) }
    val provider = form.provider ?: s.provider
    val builtIn = provider == BUILT_IN_TASKS
    // A provider with settings loads its lists once they're filled in; one without loads them right away.
    val draft = form.fields.isNotEmpty() && provider != s.provider
    LaunchedEffect(provider) { if (!draft) p.actions.onLoadLists(TaskProviderRef(provider)) }
    val lists = p.ui.state.providerLists[provider]
    // The saved provider with no lists picked shows every list; another provider starts with none, so nothing appears unasked.
    val initialUses = remember(provider, lists) {
        lists.orEmpty().associate { l ->
            val agent = if (provider == s.provider) s.lists[l.name] ?: s.lists[l.id] else null
            l.name to when {
                provider == s.provider && s.lists.isEmpty() -> ListUse.Unassigned
                agent == null -> ListUse.Hidden
                agent.isEmpty() -> ListUse.Unassigned
                else -> p.ui.agents.firstOrNull { it.id.value == agent }?.let { ListUse.Agent(it) } ?: ListUse.Unassigned
            }
        }
    }
    var uses by remember(provider, lists) { mutableStateOf(initialUses) }
    var defaultList by remember(provider) { mutableStateOf(s.defaultList.takeIf { provider == s.provider }) }
    val startBefore = rememberTextFieldState(s.startBeforeDays.toString())
    val poll = rememberTextFieldState(s.pollMinutes.toString())
    val agentOptions = listOf(ListUse.Unassigned) + p.ui.agents.map { ListUse.Agent(it) }
    val shown = lists.orEmpty().filter { uses[it.name] != ListUse.Hidden }
    // No list picked would mean every list, so an external app needs at least one.
    val nonePicked = !builtIn && !lists.isNullOrEmpty() && shown.isEmpty()
    // An external app saves only lists picked from what loaded, since none picked would mean every list.
    val ready = form.editable && (builtIn || !lists.isNullOrEmpty() || provider == s.provider && lists == null) && !nonePicked && startBefore.value().toIntOrNull() != null && poll.value().toIntOrNull() != null
    val save = {
        p.actions.onSaveTasks(SaveTasksParams(TasksSettings(
            provider = provider,
            // Built-in has one list; lists that didn't load keep their saved assignments.
            lists = when {
                // Hidden settings stay as they were: built-in's own list keeps any Agent it had.
                builtIn -> if (provider == s.provider) s.lists else emptyMap()
                lists == null && provider == s.provider -> s.lists
                else -> uses.mapNotNull { (name, use) ->
                    when (use) {
                        ListUse.Hidden -> null
                        ListUse.Unassigned -> name to ""
                        is ListUse.Agent -> name to use.agent.id.value
                    }
                }.toMap()
            },
            // Only a list still on the Board can take new tasks; otherwise the first one does.
            defaultList = if (builtIn) s.defaultList.takeIf { provider == s.provider } else defaultList?.takeIf { d -> lists == null || shown.any { it.name == d } },
            startBeforeDays = startBefore.value().toInt(),
            pollMinutes = poll.value().toInt(),
            options = form.settings().options,
        ), form.secretUpdates()))
    }
    val name = setup.providers.firstOrNull { it.id == provider }?.name ?: provider
    val info = "The Board shows your tasks from the app you pick. Agents start on a task assigned to them when it's due within " +
        "the days set under Advanced, or right away when it has no date. Write @agent in a task to assign it."
    val dirty = form != initialForm || uses != initialUses || defaultList != s.defaultList || startBefore.value() != s.startBeforeDays.toString() || poll.value() != s.pollMinutes.toString()
    DetailPane(p.back, "Tasks", error = p.ui.error, info = info, trailing = { FormActions("Save", ready, p.ui.state.saved, onSave = save, dirty = dirty) }) {
        RowGroup {
            PickerRow("Task app", setup.providers.map { it.id }, provider, { id -> taskAppLabel(id, setup) }, { form = form.select(it) }, Lucide.SquareKanban,
                hint = { id -> if (id == BUILT_IN_TASKS) "Ready now, nothing to set up" else "" })
        }
        Text(when {
            builtIn -> "Kinuvo keeps your tasks on the Server, in one list. Pick another app to use the tasks you already have."
            provider == "reminders" -> "Uses Reminders on the Server's device. Allow access, then turn on the lists you want on the Board."
            else -> "Turn on the lists you want on the Board, and pick which Agent works on each."
        }, Modifier.padding(horizontal = Spacing.space6), color = color(mutedColor), style = TextStyles.secondary)
        if (provider == "reminders") RowGroup {
            ActionRow(if (p.ui.state.testing) "Checking access…" else "Allow access to Reminders", Lucide.ShieldCheck,
                { p.actions.onAuthorizeTasks(provider) }, enabled = !p.ui.state.testing, subtitle = "The system asks you to allow Kinuvo.")
        }
        ProviderSettingsFields(name, form, p) { update -> form = update(form) }
        if (!builtIn) RowGroup("Lists") {
            when {
                lists == null && draft && p.ui.error == null -> GroupRow("Fill in the settings above, then load the lists", tint = color(mutedColor))
                lists == null && p.ui.error == null -> GroupBox { Spinner() }
                lists == null -> GroupRow("Couldn’t load lists", subtitle = if (form.fields.isNotEmpty()) "Check the settings above and load the lists again." else "Allow access or retry.", tint = color(mutedColor))
                lists.isEmpty() -> GroupRow("No lists found", tint = color(mutedColor))
                else -> lists.forEach { list ->
                    val use = uses[list.name] ?: ListUse.Hidden
                    SwitchRow(list.name, use != ListUse.Hidden, { on -> uses = uses + (list.name to if (on) ListUse.Unassigned else ListUse.Hidden) }, icon = Lucide.List)
                    if (use != ListUse.Hidden) PickerRow("Worked on by", agentOptions, use, ::useLabel, { uses = uses + (list.name to it) }, Lucide.CornerDownRight)
                }
            }
            if (nonePicked) GroupRow("Turn on at least one list", tint = color(warningColor))
            if (form.fields.isNotEmpty() && form.editable && (lists == null || form != initialForm)) ActionRow(if (p.ui.state.testing) "Loading…" else "Load lists with these settings", Lucide.RefreshCw,
                { p.actions.onLoadLists(TaskProviderRef(provider, form.settings().options, form.secretUpdates())) }, enabled = !p.ui.state.testing)
        }
        AdvancedGroup(summary = if (builtIn) "When Agents start on a task" else "When Agents start and how often Kinuvo checks") {
            if (!builtIn && shown.size > 1) PickerRow("New tasks go to", listOf<String?>(null) + shown.map { it.name }, defaultList?.takeIf { d -> shown.any { it.name == d } }, { it ?: "The first list" }, { defaultList = it })
            GroupRow("Start before due", chevron = false) { Input(startBefore, "3", Modifier.width(64.dp)); Text("days", color = color(mutedColor)) }
            if (!builtIn) GroupRow("Check for tasks every", chevron = false) { Input(poll, "5", Modifier.width(64.dp)); Text("min", color = color(mutedColor)) }
        }
    }
}

private const val BUILT_IN_TASKS = "local"

private fun taskAppLabel(id: String, setup: TasksSetup) =
    if (id == BUILT_IN_TASKS) "Built-in" else setup.providers.firstOrNull { it.id == id }?.name ?: id

private fun useLabel(use: ListUse) = when (use) {
    ListUse.Hidden -> "Off"
    ListUse.Unassigned -> "Nobody yet"
    is ListUse.Agent -> use.agent.name
}

/** Where Knowledge is kept and whether Agents update it after conversations. Saved to config.yaml. */
@Composable
internal fun KnowledgeSettingsPane(p: Pane) {
    val setup = p.ui.state.knowledge ?: return ServerLoading(p, "Knowledge")
    key(setup) {
        val path = rememberTextFieldState(setup.settings.path.orEmpty())
        val reflectionPrompt = rememberTextFieldState(setup.settings.reflectionPrompt ?: DEFAULT_REFLECTION_PROMPT)
        var reflection by remember { mutableStateOf(setup.settings.reflection) }
        var provider by remember { mutableStateOf(setup.settings.provider) }
        var notes by remember { mutableStateOf(NotesApp.of(setup.settings)) }
        val url = rememberTextFieldState(setup.settings.options["url"] ?: ANYTYPE_URL)
        val apiKey = rememberTextFieldState(setup.settings.options["apiKey"].orEmpty())
        val space = rememberTextFieldState(setup.settings.options["space"].orEmpty())
        // Conventions are per provider; switching keeps what was typed for the other one.
        val drafts = remember { setup.settings.conventions.mapValues { TextFieldState(it.value) }.toMutableMap() }
        val conventions = drafts.getOrPut(provider) { TextFieldState() }
        fun current(): KnowledgeSettings {
            val options = if (provider == "anytype") mapOf("url" to url.value(), "apiKey" to apiKey.value(), "space" to space.value()) else setup.settings.options
            return KnowledgeSettings(path.value().ifEmpty { null }.takeIf { notes == NotesApp.Folder }, reflection, provider, options, drafts.mapValues { it.value.text.toString() }, reflectionPrompt.value().takeIf { it != DEFAULT_REFLECTION_PROMPT })
        }
        val info = "Knowledge shared by every Agent: people, projects and places. " +
            "Agents with the Knowledge tool read and update it; you can undo any change from the Knowledge screen."
        DetailPane(p.back, "Knowledge", error = p.ui.error, info = info, trailing = { FormActions("Save", true, p.ui.state.saved, onSave = { p.actions.onSaveKnowledge(current()) }, dirty = formChanged(current(), p.ui.state.saved)) }) {
            val anytype = "Keep Anytype running on the Server with its API enabled. Create an API key in Anytype's settings and give the space ID. " +
                "Agents use your own types and properties, and add or link text in your notes block by block."
            RowGroup {
                PickerRow("Notes", NotesApp.entries.filter { it != NotesApp.Anytype || "anytype" in setup.providers }, notes, NotesApp::label, {
                    notes = it; provider = if (it == NotesApp.Anytype) "anytype" else "markdown"
                }, Lucide.Library)
            }
            Text(when (notes) {
                NotesApp.BuiltIn -> "Kinuvo keeps them on the Server. Pick your own notes app to use the notes you already have."
                NotesApp.Folder -> "A folder of Markdown files on the Server, e.g. in your Obsidian vault."
                NotesApp.Anytype -> anytype
            }, Modifier.padding(horizontal = Spacing.space6), color = color(mutedColor), style = TextStyles.secondary)
            if (notes == NotesApp.Anytype) RowGroup("Anytype") {
                FieldRow("API key") {
                    SecretField(p, { apiKey.setTextAndPlaceCursorAtEnd(it) }) { trailing ->
                        Input(apiKey, "API key", secret = !isReference(apiKey.value()), trailing = trailing)
                    }
                }
                FieldRow("Space ID") { Input(space, "Space ID") }
            }
            if (notes == NotesApp.Anytype) AdvancedGroup("Advanced connection", summary = "API URL", initiallyOpen = setup.settings.options["url"].let { it != null && it != ANYTYPE_URL }) {
                FieldRow("API URL") { Input(url, ANYTYPE_URL) }
            }
            if (notes == NotesApp.Folder) RowGroup("Folder") {
                FieldRow("Folder", "On the Server. To use Obsidian, point it at a folder in your vault, e.g. ~/Vault/Kinuvo.") { Input(path, "~/Vault/Kinuvo") }
                // Only on this device's own Server: a picked folder is a path on this device.
                rememberFolderPicker { path.setTextAndPlaceCursorAtEnd(it) }.takeIf { p.ui.server == Server.Embedded }?.let {
                    ActionRow("Choose folder or Obsidian vault", Lucide.FolderOpen, it)
                }
            }
            if (notes != NotesApp.BuiltIn) RowGroup("Conventions") {
                FieldRow("How you organize your notes", "In your words: which types hold people or companies, where facts go, how you link. " +
                    "Agents follow them when reading, adding and learning from conversations.") {
                    TextArea(
                        conventions,
                        if (provider == "anytype") "People are Human (profile) objects; companies are Organization.\nAdd dated facts as bullets under a Timeline heading.\nLink people to their company in the text."
                        else "People are person notes in People/.\nAdd dated facts as bullets under ## Timeline.\nLink people to their company with [[Company]].",
                        lines = 5,
                    )
                }
            }
            RowGroup("Learning") {
                SwitchRow("Learn from conversations", reflection, { reflection = it },
                    subtitle = "After a chat goes quiet, its Agent curates Memory and User Notes, and proposes Knowledge changes and Skills for your review.")
                if (reflection) {
                    // A good default most never change, folded away until asked for.
                    var editing by remember { mutableStateOf(false) }
                    val custom = reflectionPrompt.value() != DEFAULT_REFLECTION_PROMPT
                    GroupRow("Reflection prompt", { editing = !editing }, "What Agents remember and learn from a chat", Lucide.ScrollText,
                        value = if (custom) "Custom" else "Default", chevron = false) {
                        Icon(if (editing) Lucide.ChevronUp else Lucide.ChevronDown, Modifier.size(16.dp), tint = color(mutedColor))
                    }
                    if (editing) {
                        FieldRow("Instructions", "Shared by every Agent on this Server. Knowledge changes and Skill drafts always need your Approval. Conventions and current context are added automatically.") {
                            TextArea(reflectionPrompt, "Reflection instructions", lines = 8)
                        }
                        ActionRow("Reset prompt to default", Lucide.RotateCcw, { reflectionPrompt.setTextAndPlaceCursorAtEnd(DEFAULT_REFLECTION_PROMPT) }, enabled = custom)
                    }
                }
            }
            // Built-in notes have nothing to test.
            if (notes != NotesApp.BuiltIn) TestGroup(if (p.ui.state.testing) "Testing…" else "Test", !p.ui.state.testing, { p.actions.onTestKnowledge(current()) },
                p.ui.state.knowledgeTest?.let { t -> t.error?.let { "Couldn't read it: $it" } to t.summary.let { "Works: $it" } })
        }
    }
}

private const val ANYTYPE_URL = "http://127.0.0.1:31009"

/** Where Knowledge is kept: Kinuvo's own notes, or the user's notes app. */
private enum class NotesApp(val label: String) {
    BuiltIn("Built-in"), Folder("Markdown / Obsidian"), Anytype("Anytype");

    companion object {
        fun of(settings: KnowledgeSettings) = when {
            settings.provider == "anytype" -> Anytype
            settings.path != null -> Folder
            else -> BuiltIn
        }
    }
}

/** A Test row, and what the last test found: [result] is an error, else a success. */
@Composable
internal fun TestGroup(label: String, enabled: Boolean, onTest: () -> Unit, result: Pair<String?, String>?) = RowGroup {
    ActionRow(label, Lucide.PlugZap, onTest, enabled = enabled)
    result?.let { (error, ok) -> GroupBox { if (error != null) Pill(error, tone = Tone.Danger, icon = Lucide.CircleX) else Pill(ok, tone = Tone.Success, icon = Lucide.CircleCheck) } }
}

/** A spinner while server-wide settings load; if loading failed, the error and a way to retry. */
@Composable
internal fun ServerLoading(p: Pane, title: String) {
    val error = p.ui.error
    DetailPane(p.back, title) {
        if (error == null) Box(Modifier.fillMaxWidth().padding(Spacing.space24), contentAlignment = Alignment.Center) { Spinner() }
        else LoadFailure(error, onAction = p.actions.onReloadServer)
    }
}
