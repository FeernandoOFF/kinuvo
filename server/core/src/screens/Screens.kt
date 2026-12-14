package kinuvo.server.screens

import arrow.core.raise.Raise
import arrow.core.raise.context.either
import arrow.core.raise.context.raise
import kinuvo.server.plugin.BrowserService
import kinuvo.server.plugin.BrowserTabNotFound
import kinuvo.server.plugin.ScreenConflict
import kinuvo.server.plugin.ScreenGate
import kinuvo.server.plugin.ScreenSource
import kinuvo.server.*
import kinuvo.protocol.browser.*
import kinuvo.protocol.computer.*
import kinuvo.protocol.screen.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.uuid.Uuid
import kotlin.time.Duration
import kotlin.time.TimeSource

/** One authenticated connection's subscriptions and control claims. */
class Screens internal constructor(
    private val computers: Computers,
    private val browser: () -> BrowserService?,
    private val validate: suspend context(Raise<ScreenError>) (BrowserOwner) -> Unit,
    private val scope: CoroutineScope,
    private val device: () -> String,
    private val budget: ScreenBudget,
    private val emit: (ScreenFrame) -> Unit,
    private val status: (ScreenStreamStatus) -> Unit,
    watchable: Boolean = true,
) {
    private val lock = Mutex()
    private var closed = !watchable
    private val failures = co.touchlab.stately.collections.ConcurrentMutableMap<ScreenRef, String>()
    private data class Watch(val ref: ScreenRef, val view: ScreenView, val job: Job)
    private val watches = mutableMapOf<String, Watch>()
    private val held = mutableMapOf<ScreenRef, Long>()

    context(_: Raise<ScreenError>)
    private fun service() = browser() ?: raise(ScreenError.BrowserUnavailable)

    /** A stale control or frame claim is the caller's conflict to resolve; anything else stays an internal failure. */
    context(_: Raise<ScreenError>)
    private inline fun <T> conflicting(block: () -> T): T = try { block() } catch (e: ScreenConflict) { raise(ScreenError.Conflict(e.message.orEmpty())) }

    /** The Browser refusals and lookup failures the Screen operations declare; any other plugin failure stays internal. */
    context(_: Raise<ScreenError>)
    private inline fun <T> guarded(block: () -> T): T = try { block() }
    catch (e: BrowserTabNotFound) { raise(ScreenError.NoTab(e.tabId)) }
    catch (e: ServerException) { if (e.error == BrowserError.Disabled) raise(ScreenError.BrowserDisabled) else throw e }

    context(_: Raise<ScreenError>)
    private suspend fun source(ref: ScreenRef): ScreenSource = when (ref.source) {
        "computer" -> {
            if (ref.owner != null) raise(ScreenError.Invalid("A Computer screen has no owner"))
            if (computers.all().none { it.id == ref.id }) raise(ScreenError.NoComputer(ref.id))
            computers.screen(ref.id)
        }
        "browser" -> { val owner = ref.owner ?: raise(ScreenError.Invalid("A Browser screen needs its owner")); validate(owner); service().screen(owner, ref.id) }
        else -> raise(ScreenError.Invalid("Unknown Screen source '${ref.source}'"))
    }

    context(_: Raise<ScreenError>)
    private suspend fun gate(ref: ScreenRef): ScreenGate {
        source(ref)
        return if (ref.source == "computer") computers.gate(ref.id) else service().gate(requireNotNull(ref.owner), ref.id)
    }

    context(_: Raise<ScreenError>)
    suspend fun list(owner: BrowserOwner?): List<ScreenInfo> = guarded {
        owner?.let { validate(it) }
        val result = computers.list().map { c ->
            val ref = ScreenRef("computer", c.id)
            ScreenInfo(ref, c.name, source(ref).capabilities, if (c.available) ScreenStatus.Ready else ScreenStatus.Unavailable, gate(ref).state.value)
        }
        val owners = owner?.let { listOf(it) } ?: browser()?.owners().orEmpty()
        result + owners.flatMap { current ->
            validate(current)
            service().tabs(current).map { tab ->
                val ref = ScreenRef("browser", tab.id, current)
                ScreenInfo(ref, tab.title, source(ref).capabilities, if (failures[ref] == null) ScreenStatus.Ready else ScreenStatus.Failed, gate(ref).state.value, currentUrl = tab.url)
            }
        }
    }

    context(_: Raise<ScreenError>)
    suspend fun watch(p: ScreenWatch): ScreenSubscription = guarded { lock.withLock {
        if (closed) raise(ScreenError.Conflict("Screen connection closed"))
        if (watches.size >= 4) raise(ScreenError.Conflict("Too many Screen subscriptions"))
        val source = source(p.screen)
        gate(p.screen) // Validate ownership before starting production.
        val id = Uuid.random().toString()
        val epoch = Uuid.random().toString()
        val view = ScreenView(p.screen, id, epoch, 1024 * 1024)
        conflicting { budget.acquire(device()) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                var last = TimeSource.Monotonic.markNow() - Duration.parse("2s")
                source.frames(p.thumbnail).collect { sample ->
                    check(sample.image.length <= 1024 * 1024) { "Screen image exceeds the delivery budget" }
                    failures.remove(p.screen)
                    if (!p.thumbnail || last.elapsedNow().inWholeMilliseconds >= 1000) {
                        last = TimeSource.Monotonic.markNow()
                        view.offer(sample)
                        view.poll()?.let(emit)
                    }
                }
                view.close()
                status(ScreenStreamStatus(id, ScreenStatus.Unavailable, "Screen stream ended"))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { view.close(); failures[p.screen] = e.message ?: "Screen failed"; status(ScreenStreamStatus(id, ScreenStatus.Failed, e.message)) }
        }
        watches[id] = Watch(p.screen, view, job)
        job.start()
        ScreenSubscription(id, epoch)
    } }

    suspend fun unwatch(id: String) {
        val watch = lock.withLock { watches.remove(id) } ?: return
        try { watch.job.cancelAndJoin(); watch.view.close() }
        finally { budget.release(device()) }
    }

    context(_: Raise<ScreenError>)
    suspend fun ack(p: ScreenFrameAck) {
        val watch = lock.withLock { watches[p.subscription] } ?: raise(ScreenError.NoSubscription)
        guarded { gate(watch.ref) }
        conflicting { watch.view.ack(p) }
        watch.view.poll()?.let(emit)
    }

    context(_: Raise<ScreenError>)
    suspend fun control(holder: String, p: ScreenControlRequest): ScreenControl = guarded { lock.withLock {
        if (closed) raise(ScreenError.Conflict("Screen connection closed"))
        val gate = gate(p.screen)
        val result = conflicting { if (p.take) gate.acquire(holder, p.generation, steal = p.steal) else gate.release(holder, p.generation) }
        if (p.take) held.put(p.screen, result.generation) else held.remove(p.screen)
        if (p.screen.source == "browser") service().controlChanged(requireNotNull(p.screen.owner), p.screen.id)
        else computers.takeover(p.screen.id, p.take)
        result
    } }

    context(_: Raise<ScreenError>)
    suspend fun input(holder: String, p: ScreenInputRequest): ScreenInputResult = guarded {
        val watch = lock.withLock { watches[p.subscription] } ?: raise(ScreenError.NoSubscription)
        val ref = watch.ref
        val inputs = source(ref).capabilities.inputs
        p.input.actions.forEach { action ->
            if (action.kind.action !in inputs) raise(ScreenError.Invalid("Unsupported Screen input"))
            if (ref.source == "browser") when (action.kind) {
                ScreenActionKind.Tap -> if (action.x == null || action.y == null) raise(ScreenError.Invalid("A tap needs a position"))
                ScreenActionKind.Type -> if ((action.text?.length ?: 0) > BrowserTextLimit) raise(ScreenError.Invalid("Not performed: text is too long"))
                ScreenActionKind.Key -> if (!isBrowserKey(action.key)) raise(ScreenError.Invalid("Unsupported key"))
                else -> {}
            }
        }
        val gate = gate(ref)
        conflicting { watch.view.input(holder, p.input, gate) { action ->
            if (ref.source == "computer") computers.input(ref.id, ComputerAction(ComputerActionKind.entries.single { it.action == action.kind.action },
                x = action.x, y = action.y, toX = action.toX, toY = action.toY, text = action.text, key = action.key, direction = action.direction))
            else {
                val kind = when (action.kind) {
                    ScreenActionKind.Tap -> BrowserAction.Click
                    ScreenActionKind.Type -> BrowserAction.Type
                    ScreenActionKind.Key -> BrowserAction.Key
                    ScreenActionKind.Scroll -> BrowserAction.Scroll
                    else -> error("Unsupported Browser input")
                }
                requireNotNull(browser()).userCommand(BrowserCommand(requireNotNull(ref.owner), kind, ref.id,
                    text = if (kind == BrowserAction.Key) action.key else action.text, x = action.x,
                    y = if (kind == BrowserAction.Scroll) if (action.direction == "up") -500 else 500 else action.y))
            }
        } }
    }

    context(_: Raise<ScreenError>)
    suspend fun open(holder: String, p: ScreenOpen): ScreenInfo = guarded {
        // Checked before the tab opens, so a refused open leaves nothing behind.
        if (lock.withLock { closed }) raise(ScreenError.Conflict("Screen connection closed"))
        validate(p.owner)
        val browser = service()
        val opening = browser.openingGate(p.owner)
        val claim = conflicting { opening.acquire(holder, opening.state.value.generation) }
        try {
            val frame = conflicting {
                opening.input(holder, claim.generation) {
                    requireNotNull(browser.userCommand(BrowserCommand(p.owner, BrowserAction.Open, text = p.url)))
                }
            }
            val ref = ScreenRef("browser", frame.tab.id, p.owner)
            control(holder, ScreenControlRequest(ref, 0, true))
            list(p.owner).single { it.ref == ref }
        } finally { opening.release(holder, claim.generation) }
    }

    context(_: Raise<ScreenError>)
    suspend fun command(holder: String, p: ScreenCommand): Unit = guarded {
        if (p.screen.source != "browser") raise(ScreenError.Invalid("Commands are for Browser screens"))
        // Closing a tab needs no takeover, unless another Device holds it; the Agent sees it gone on its next step.
        if (p.action == ScreenCommandKind.Close) {
            gate(p.screen).state.value.holder?.let { if (it != holder) raise(ScreenError.Conflict("Another Device controls this tab")) }
            service().userCommand(BrowserCommand(requireNotNull(p.screen.owner), BrowserAction.Close, p.screen.id))
            return@guarded
        }
        if (p.action == ScreenCommandKind.Resize && !source(p.screen).capabilities.resize) raise(ScreenError.Invalid("Viewport resizing is unavailable"))
        val gate = gate(p.screen)
        val browser = service()
        conflicting { gate.input(holder, p.generation) {
            browser.userCommand(BrowserCommand(requireNotNull(p.screen.owner), when (p.action) {
                ScreenCommandKind.Navigate -> BrowserAction.Navigate
                ScreenCommandKind.Back -> BrowserAction.Back
                ScreenCommandKind.Forward -> BrowserAction.Forward
                ScreenCommandKind.Resize -> BrowserAction.Resize
                ScreenCommandKind.Close -> BrowserAction.Close
            }, p.screen.id, text = p.text, width = p.width, height = p.height))
        } }
        Unit
    }

    suspend fun close(holder: String) {
        val (ids, refs) = lock.withLock { closed = true; watches.keys.toList() to held.toList() }
        refs.forEach { (ref, generation) ->
            runCatching {
                either<ScreenError, Unit> {
                    gate(ref).disconnect(holder, generation)
                    if (ref.source == "browser") service().controlChanged(requireNotNull(ref.owner), ref.id)
                }
            }
        }
        ids.forEach { unwatch(it) }
    }
}
