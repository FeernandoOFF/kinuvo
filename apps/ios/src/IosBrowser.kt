package dev.kinuvo.ios.embedded

import kinuvo.plugins.browser.BrowserDom
import kinuvo.plugins.browser.BrowserObservation
import kinuvo.plugins.browser.browserDeadline
import kinuvo.plugins.browser.browserDestination
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.browser.*
import kinuvo.protocol.screen.*
import kinuvo.server.plugin.BrowserService
import kinuvo.server.plugin.ScreenGate
import kinuvo.server.plugin.ScreenSource
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.coroutines.resume
import kotlin.uuid.Uuid

/** WKWebView tabs owned by Swift; every reply is "ok:<value>" or "error:<message>" and arrives on the main thread. */
interface IosBrowserHost {
    fun listen(listener: (String, String) -> Unit)
    fun create(tab: String, agent: String, completion: (String) -> Unit)
    fun load(tab: String, url: String, completion: (String) -> Unit)
    fun history(tab: String, back: Boolean, completion: (String) -> Unit)
    fun stop(tab: String)
    fun control(tab: String, held: Boolean)
    fun evaluate(tab: String, script: String, completion: (String) -> Unit)
    fun snapshot(tab: String, completion: (String) -> Unit)
    fun info(tab: String, completion: (String) -> Unit)
    fun close(tab: String)
    fun deleteAgent(agent: String, completion: (String) -> Unit)
    fun clearData(agent: String, completion: (String) -> Unit)
}

/** Tab records belong to Main; ScreenGate arbitrates Agent and user work, like the Android runtime. */
class IosBrowserRuntime(private val host: IosBrowserHost) : BrowserService {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tabs = linkedMapOf<String, Tab>()
    private val opening = HashMap<BrowserOwner, ScreenGate>()
    private val deletedAgents = HashSet<AgentId>()
    private var authorizeOwner: suspend (BrowserOwner) -> Unit = {}
    private var changed: (BrowserOwner) -> Unit = {}
    private var closed = false

    init {
        host.listen { id, event ->
            val tab = tabs[id] ?: return@listen
            when (event) {
                "gone" -> {
                    tab.failure = "Browser renderer exited. Close this tab and open a new one."
                    tab.navigation?.completeExceptionally(IllegalStateException(tab.failure!!))
                    tab.frames.tryEmit(Result.failure(IllegalStateException(tab.failure!!)))
                }
                "title" -> {}
                "started" -> { tab.observation.invalidate(); tab.geometry++ }
                else -> when {
                    event == "dialog-open" -> { tab.dialogs++; return@listen }
                    event == "dialog-closed" -> { tab.dialogs = maxOf(0, tab.dialogs - 1); return@listen }
                    event.startsWith("dialog:") -> { tab.notes += event.removePrefix("dialog:"); return@listen }
                    event.startsWith("popup:") -> {
                        val child = Tab(event.removePrefix("popup:"), tab.owner)
                        tabs[child.id] = child
                        tab.notes += "pop-up opened as tab ${child.id}"
                        changed(tab.owner)
                        return@listen
                    }
                    else -> tab.observation.invalidate()
                }
            }
            refresh(tab)
        }
    }

    override fun authorize(check: suspend (BrowserOwner) -> Unit) { authorizeOwner = check }
    override fun onChange(listener: (BrowserOwner) -> Unit) { changed = listener }
    override fun openingGate(owner: BrowserOwner) = opening.getOrPut(owner) { ScreenGate() }

    private class Tab(val id: String, val owner: BrowserOwner) {
        val gate = ScreenGate()
        val observation = BrowserObservation()
        val lock = Mutex()
        val frames = MutableSharedFlow<Result<ScreenSample>>(replay = 1, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        var viewers = 0
        var dialogs = 0
        var producer: Job? = null
        var navigation: CompletableDeferred<Unit>? = null
        var geometry = 0L
        var title = "Browser tab"
        var url = "about:blank"
        var failure: String? = null
        var closed = false
        val notes = mutableListOf<String>()
    }

    private suspend fun validate(owner: BrowserOwner) {
        check(!closed && owner.agentId !in deletedAgents) { "Browser or Agent is closed" }
        authorizeOwner(owner)
    }
    private suspend fun tab(owner: BrowserOwner, id: String): Tab {
        validate(owner)
        return requireNotNull(tabs[id]?.takeIf { it.owner == owner }) { "No Browser tab for this Agent" }
    }
    private fun ready(tab: Tab) = check(!tab.closed && tab.failure == null) { tab.failure ?: "Browser tab is closed" }

    override suspend fun owners(): List<BrowserOwner> = withContext(Dispatchers.Main.immediate) { tabs.values.map { it.owner }.distinct() }
    override suspend fun tabs(owner: BrowserOwner): List<BrowserTab> = withContext(Dispatchers.Main.immediate) {
        validate(owner); tabs.values.filter { it.owner == owner }.map(::info)
    }
    override suspend fun gate(owner: BrowserOwner, tabId: String): ScreenGate = withContext(Dispatchers.Main.immediate) { tab(owner, tabId).gate }
    override suspend fun controlChanged(owner: BrowserOwner, tabId: String) = withContext(Dispatchers.Main.immediate) {
        val tab = tab(owner, tabId)
        tab.observation.invalidate()
        host.control(tab.id, tab.gate.state.value.holder != null)
        changed(owner)
    }
    override suspend fun command(command: BrowserCommand, user: Boolean): BrowserFrame? {
        check(!user) { "Use Screen control and frame-bound input" }
        val gate = if (command.action == BrowserAction.Open) openingGate(command.owner) else gate(command.owner, requireNotNull(command.tabId))
        return gate.agent { execute(command, false) }
    }
    override suspend fun userCommand(command: BrowserCommand): BrowserFrame? = execute(command, true)

    private suspend fun execute(command: BrowserCommand, user: Boolean): BrowserFrame? = withContext(Dispatchers.Main.immediate) {
        validate(command.owner)
        if (command.action == BrowserAction.Open) {
            require(tabs.size < MAX_TABS) { "Close a Browser tab before opening another (iOS limit: $MAX_TABS)" }
            val destination = browserDestination(command.text ?: "about:blank")
            val tab = create(command.owner)
            try { return@withContext tab.lock.withLock { navigate(tab, destination); capture(tab, !user) } }
            catch (e: Throwable) { remove(tab); throw e }
        }
        val tab = tab(command.owner, requireNotNull(command.tabId))
        tab.lock.withLock {
            val control = tab.gate.state.value
            if (user) check(control.holder != null && !control.suspended && !control.draining || command.action == BrowserAction.Close) { "Not performed: take over this tab before sending input" }
            else check(control.holder == null && !control.suspended && !control.draining) { "Not performed: the user controls this tab. Wait for explicit handback." }
            if (command.action == BrowserAction.Capture) return@withLock capture(tab, !user)
            if (!user && command.action != BrowserAction.Close) {
                tab.observation.requireGeneration(control.generation)
                if (command.action in setOf(BrowserAction.Click, BrowserAction.Type)) tab.observation.requireReference(command.revision, control.generation)
            }
            val previousRevision = tab.observation.revision
            tab.observation.invalidate()
            if (!user) tab.geometry++
            try {
                when (command.action) {
                    BrowserAction.Navigate -> navigate(tab, browserDestination(requireNotNull(command.text)))
                    BrowserAction.Back, BrowserAction.Forward -> {
                        val back = command.action == BrowserAction.Back
                        navigation(tab) { done -> host.history(tab.id, back, done) }
                    }
                    BrowserAction.Click -> if (user) {
                        val x = requireNotNull(command.x).also { require(it in 0 until WIDTH) }
                        val y = requireNotNull(command.y).also { require(it in 0 until HEIGHT) }
                        evaluate(tab, tap(x, y))
                    } else semantic(tab, command, previousRevision)
                    BrowserAction.Type -> {
                        require(command.text.orEmpty().length <= 16_384) { "Not performed: text is too long" }
                        if (user) evaluate(tab, insert(command.text.orEmpty())) else semantic(tab, command, previousRevision)
                    }
                    BrowserAction.Key -> {
                        check(user) { "Agent input uses semantic references" }
                        evaluate(tab, key(requireNotNull(command.text)))
                    }
                    BrowserAction.Scroll -> evaluate(tab, scroll((command.y ?: 500).coerceIn(-2000, 2000)))
                    BrowserAction.Wait -> delay((command.y ?: 500).coerceIn(0, 5000).toLong())
                    BrowserAction.Close -> { remove(tab); return@withLock null }
                    else -> error("Unsupported Browser action")
                }
                capture(tab, !user)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { throw IllegalStateException(BrowserDom.failure(e.message), e) }
            finally { changed(command.owner) }
        }
    }

    private suspend fun reply(block: ((String) -> Unit) -> Unit): String {
        val raw = suspendCancellableCoroutine { continuation -> block { if (continuation.isActive) continuation.resume(it) } }
        check(!raw.startsWith("error:")) { raw.removePrefix("error:") }
        return raw.removePrefix("ok:")
    }
    private suspend fun evaluate(tab: Tab, script: String): String = coroutineScope {
        val work = async { evaluateOnce(tab, script) }
        while (true) {
            withTimeoutOrNull(5000) { work.await() }
            if (work.isCompleted) return@coroutineScope work.await()
            if (tab.dialogs == 0) { work.cancel(); throw IllegalStateException("Browser timed out; outcome may be unknown. Capture and inspect before continuing.") }
        }
        error("unreachable")
    }
    private suspend fun evaluateOnce(tab: Tab, script: String): String {
        ready(tab)
        val wrapped = """(() => {try {return JSON.stringify({ok:true,value:($script)});} catch(e) {return JSON.stringify({ok:false,error:String(e.message||e)});}})()"""
        val result = Json.parseToJsonElement(reply { host.evaluate(tab.id, wrapped, it) }).jsonObject
        ready(tab)
        check(result.getValue("ok").jsonPrimitive.boolean) { result["error"]?.jsonPrimitive?.content ?: "Browser script failed" }
        return result.getValue("value").jsonPrimitive.content
    }
    private suspend fun semantic(tab: Tab, command: BrowserCommand, revision: String) {
        evaluate(tab, BrowserDom.action(revision, command.ref.orEmpty(), command.text.orEmpty().takeIf { command.action == BrowserAction.Type }))
        if (command.action == BrowserAction.Type) {
            delay(100)
            evaluate(tab, BrowserDom.verify())
        }
    }
    private suspend fun image(tab: Tab): String = browserDeadline(10_000) { ready(tab); reply { host.snapshot(tab.id, it) } }
    private suspend fun refreshInfo(tab: Tab) {
        runCatching { Json.parseToJsonElement(reply { host.info(tab.id, it) }).jsonObject }.getOrNull()?.let {
            tab.title = it["title"]?.jsonPrimitive?.content.orEmpty().take(200)
            tab.url = it["url"]?.jsonPrimitive?.content.orEmpty()
        }
    }
    private suspend fun capture(tab: Tab, semantic: Boolean): BrowserFrame {
        val generation = tab.gate.state.value.generation
        val revision = Uuid.random().toString()
        val data = if (semantic) Json.parseToJsonElement(evaluate(tab, BrowserDom.capture(revision))).jsonObject else null
        val image = if (semantic) image(tab) else null
        refreshInfo(tab)
        if (semantic) tab.observation.capture(revision, generation)
        val elements = data?.getValue("elements")?.jsonArray?.map { item ->
            val element = item.jsonObject
            BrowserElement(element.getValue("ref").jsonPrimitive.content, element.getValue("role").jsonPrimitive.content, element.getValue("label").jsonPrimitive.content,
                value = element["value"]?.jsonPrimitive?.content,
                options = element["options"]?.jsonArray?.map { it.jsonPrimitive.content },
                checked = element["checked"]?.jsonPrimitive?.boolean)
        }.orEmpty()
        return BrowserFrame(info(tab), if (semantic) revision else "", elements, image, WIDTH, HEIGHT, (if (semantic) notes(tab) else "") + data?.get("text")?.jsonPrimitive?.content.orEmpty())
    }

    private fun notes(tab: Tab): String {
        if (tab.notes.isEmpty()) return ""
        return tab.notes.joinToString("\n", postfix = "\n") { "[browser: $it]" }.also { tab.notes.clear() }
    }

    private suspend fun create(owner: BrowserOwner): Tab {
        val tab = Tab(Uuid.random().toString(), owner)
        reply { host.create(tab.id, owner.agentId.value, it) }
        tabs[tab.id] = tab
        changed(owner)
        return tab
    }
    private suspend fun navigate(tab: Tab, url: String) = navigation(tab) { done -> host.load(tab.id, url, done) }
    private suspend fun navigation(tab: Tab, start: ((String) -> Unit) -> Unit) {
        ready(tab)
        val finished = CompletableDeferred<Unit>()
        tab.navigation = finished
        try {
            start { raw -> if (raw.startsWith("error:")) finished.completeExceptionally(IllegalStateException(raw.removePrefix("error:"))) else finished.complete(Unit) }
            while (true) {
                if (withTimeoutOrNull(30_000) { finished.await() } != null) break
                if (tab.dialogs == 0) throw IllegalStateException("Browser timed out; outcome may be unknown. Capture and inspect before continuing.")
            }
        } catch (e: Throwable) { host.stop(tab.id); throw e }
        finally { tab.navigation = null }
        refreshInfo(tab)
    }
    private fun info(tab: Tab) = BrowserTab(tab.id, tab.owner.agentId, tab.title.ifBlank { "Browser tab" }, tab.url.substringBefore('?').substringBefore('#'), tab.gate.state.value.holder != null)
    private fun refresh(tab: Tab) { scope.launch { refreshInfo(tab); changed(tab.owner) } }

    override fun screen(owner: BrowserOwner, tabId: String): ScreenSource = object : ScreenSource {
        override val ref = ScreenRef("browser", tabId, owner)
        override val capabilities = ScreenCapabilities(ScreenDelivery.CaptureRefresh, setOf("tap", "type", "key", "scroll"), navigation = true, tabs = true,
            keys = BrowserKeys, modifiers = BrowserModifiers)
        override fun frames(thumbnail: Boolean): Flow<ScreenSample> = flow {
            val current = withContext(Dispatchers.Main.immediate) {
                tab(owner, tabId).also { tab ->
                    tab.viewers++
                    if (tab.producer == null) tab.producer = scope.launch {
                        try {
                            while (isActive) {
                                validate(owner); ready(tab)
                                if (tab.lock.isLocked) { delay(100); continue }
                                val before = tab.geometry
                                val image = image(tab)
                                if (before == tab.geometry && !tab.lock.isLocked) tab.frames.emit(Result.success(ScreenSample(image, WIDTH, HEIGHT, before.toString())))
                                delay(333)
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { tab.frames.emit(Result.failure(e)) }
                    }
                }
            }
            try { emitAll(current.frames.map { it.getOrThrow() }) }
            finally { withContext(NonCancellable + Dispatchers.Main.immediate) {
                current.viewers--
                if (current.viewers == 0) { current.producer?.cancel(); current.producer = null; current.frames.resetReplayCache() }
            } }
        }
    }

    private fun remove(tab: Tab) {
        if (tabs.remove(tab.id) !== tab) return
        tab.closed = true
        tab.gate.close(); tab.observation.invalidate(); tab.producer?.cancel()
        tab.navigation?.completeExceptionally(IllegalStateException("Browser tab closed"))
        tab.frames.tryEmit(Result.failure(IllegalStateException("Browser tab closed")))
        host.close(tab.id); changed(tab.owner)
    }
    override suspend fun release(agentId: AgentId) = withContext(Dispatchers.Main.immediate) {
        tabs.values.filter { it.owner.agentId == agentId }.toList().forEach(::remove)
        opening.keys.filter { it.agentId == agentId }.forEach { opening.remove(it)?.close() }
    }
    override suspend fun deleteAgent(agentId: AgentId) {
        withContext(Dispatchers.Main.immediate) { deletedAgents.add(agentId) }
        release(agentId)
        reply { host.deleteAgent(agentId.value, it) }
    }
    override suspend fun clearData(agentId: AgentId) {
        release(agentId)
        reply { host.clearData(agentId.value, it) }
    }
    override suspend fun close() = withContext(Dispatchers.Main.immediate) {
        closed = true
        tabs.values.toList().forEach(::remove)
        opening.values.forEach { it.close() }; opening.clear()
        scope.cancel()
    }

    private companion object {
        const val WIDTH = 1280
        const val HEIGHT = 800
        const val MAX_TABS = 8
        fun quote(value: String) = JsonPrimitive(value).toString()
        fun tap(x: Int, y: Int) = """(() => {const el=document.elementFromPoint($x,$y);if(!el)throw Error('Nothing at this point');if(el.focus)el.focus();el.click();return 'done';})()"""
        fun insert(text: String) = """(() => {
            const el=document.activeElement,text=${quote(text)};
            if(!el||el===document.body)throw Error('Focus a text field first');
            if(el.isContentEditable){if(!document.execCommand('insertText',false,text))throw Error('This field did not accept text');}
            else if(el.matches('input,textarea')){const s=el.selectionStart??el.value.length,e=el.selectionEnd??s;el.setRangeText(text,s,e,'end');el.dispatchEvent(new Event('input',{bubbles:true}));}
            else throw Error('This field did not accept text');
            return 'done';})()"""
        fun scroll(dy: Int) = """(() => {
            let el=document.elementFromPoint(${WIDTH / 2},${HEIGHT / 2});
            while(el&&el!==document.body&&el!==document.documentElement){const o=getComputedStyle(el).overflowY;if((o==='auto'||o==='scroll')&&el.scrollHeight>el.clientHeight)break;el=el.parentElement;}
            if(!el||el===document.body||el===document.documentElement)window.scrollBy(0,$dy);else el.scrollBy(0,$dy);
            return 'done';})()"""
        fun key(chord: String): String {
            val parts = chord.split('+')
            val name = parts.last()
            require(name in BrowserKeys) { "Unsupported Browser key" }
            require(parts.dropLast(1).all { it in BrowserModifiers }) { "Unsupported Browser modifier" }
            val modifiers = parts.dropLast(1)
            val flags = modifiers.joinToString(",") { "${it.replaceFirstChar(Char::lowercase).replace("control", "ctrl")}Key:true" }
            val step = if ("Shift" in modifiers) -1 else 1
            return """(() => {
                const el=document.activeElement||document.body,k=${quote(name)};
                const init={key:k,bubbles:true,cancelable:true${if (flags.isEmpty()) "" else ",$flags"}};
                if(!el.dispatchEvent(new KeyboardEvent('keydown',init)))return 'done';
                if(k==='Enter'){const f=el.form;if(el.matches('textarea,[contenteditable=true]'))document.execCommand('insertLineBreak');else if(f)f.requestSubmit?f.requestSubmit():f.submit();else el.click();}
                else if(k==='Backspace'||k==='Delete'){if(el.isContentEditable)document.execCommand(k==='Delete'?'forwardDelete':'delete');else if(el.matches('input,textarea')){const s=el.selectionStart,e=el.selectionEnd;if(s!==e)el.setRangeText('',s,e,'end');else if(k==='Backspace'&&s>0)el.setRangeText('',s-1,s,'end');else if(k==='Delete')el.setRangeText('',s,s+1,'end');el.dispatchEvent(new Event('input',{bubbles:true}));}}
                else if(k==='Escape')el.blur();
                else if(k==='Tab'){const all=[...document.querySelectorAll('a[href],button,input,textarea,select,[tabindex]')].filter(e=>!e.disabled&&e.tabIndex>=0&&e.getClientRects().length);const i=all.indexOf(el);const n=all[(i+$step+all.length)%all.length];n&&n.focus();}
                else if(k==='ArrowDown')window.scrollBy(0,80);else if(k==='ArrowUp')window.scrollBy(0,-80);
                else if(k==='PageDown')window.scrollBy(0,${HEIGHT - 80});else if(k==='PageUp')window.scrollBy(0,-${HEIGHT - 80});
                else if(k==='Home')window.scrollTo(0,0);else if(k==='End')window.scrollTo(0,document.body.scrollHeight);
                el.dispatchEvent(new KeyboardEvent('keyup',init));return 'done';})()"""
        }
    }
}
