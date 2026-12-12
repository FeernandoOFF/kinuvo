package kinuvo.app.session

import kinuvo.protocol.agent.AgentOperations
import kinuvo.app.connection.*
import kinuvo.protocol.voice.VoiceOperations
import kinuvo.app.agent.*

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kinuvo.protocol.Api
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.voice.VoiceSetup

/** Turns what the user says into text as they talk. Callbacks arrive on the main thread. */
interface Transcriber {
    /** Asks for microphone and speech recognition access; [completion] gets why it's denied, or null. */
    fun authorize(completion: (String?) -> Unit)
    /** Transcribes the microphone, replacing any earlier listen; with [untilPause], [onFinal] fires once the user pauses. */
    fun listen(untilPause: Boolean, onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit)
    /** Finalizes an offline recording; streaming engines already have [text]. */
    fun finish(text: String, onFinal: (String) -> Unit, onError: (String) -> Unit) { stop(); onFinal(text) }
    /** Stops listening and releases the microphone. */
    fun stop()
}

/** Reads text aloud. Callbacks arrive on the main thread. */
interface Synthesizer {
    /** Queues [text] after anything still being spoken; [onDone] fires once it's spoken or stopped. */
    fun speak(text: String, onDone: () -> Unit)
    fun speak(text: String, onDone: () -> Unit, onError: (String) -> Unit) { speak(text, onDone) }
    fun stopSpeaking()
}

/**
 * The Device's own recognizer and voice (Apple's on iOS): the default for every part of Voice chat the Server's
 * [VoiceSetup] doesn't provide. Engines without echo cancellation use [SpeechEngine.halfDuplex].
 */
interface SpeechEngine : Transcriber, Synthesizer {
    /** Releases the microphone during Agent replies to avoid transcribing speaker output. */
    val halfDuplex: Boolean get() = false
    /** Whether it transcribes and reads aloud; a Device that only holds live calls (the browser) says no. */
    val speaks: Boolean get() = true
    /** Stops listening and speaking and releases the audio. */
    override fun stop()
}

internal object DeviceAudio {
    private val owners = mutableMapOf<Any, Any>()
    private fun key(device: Any): Any = if (device is ServerSpeech) device.audioDevice else device
    fun acquire(device: Any, owner: Any): Boolean {
        val key = key(device)
        if (owners[key]?.let { it !== owner } == true) return false
        owners[key] = owner
        return true
    }
    fun release(device: Any, owner: Any) {
        val key = key(device)
        if (owners[key] === owner) owners.remove(key)
    }
}

enum class VoicePhase { Off, Starting, Listening, Thinking, Speaking }

/**
 * [heard] is what the user is saying. [spoken] holds the reply's messages being read aloud, by item ID, with how far
 * into their text speech has reached. [paused] stops listening until resumed; [holding] listens through pauses while
 * the user holds to talk. [speaker] reads replies aloud.
 */
data class VoiceChatState(
    val phase: VoicePhase = VoicePhase.Off,
    val heard: String = "",
    val spoken: Map<String, Int> = emptyMap(),
    val paused: Boolean = false,
    val holding: Boolean = false,
    val speaker: Boolean = true,
    val error: String? = null,
    /** A live call, where the model hears turns itself, so there is no holding to talk. */
    val live: Boolean = false,
    val caption: String = "",
    val inputLevel: Float = 0f,
    val outputLevel: Float = 0f,
) {
    val active get() = phase != VoicePhase.Off || error != null
}

/**
 * A voice conversation in the open Session. [SpeechVoiceChat] turns speech into messages and replies into speech;
 * [LiveCallVoiceChat] holds a live call with the Server's model behind the same controls.
 */
interface VoiceChat {
    val state: StateFlow<VoiceChatState>
    fun start()
    fun end()
    /** Cuts any reply short and stops listening until [resume]. */
    fun pause()
    fun resume()
    /** Starts the user's turn by hand, cutting any reply short; it lasts through pauses until [letGo]. */
    fun hold()
    /** Ends a [hold] and sends what was heard; hands-free listening carries on after the reply unless paused. */
    fun letGo()
    /** Cuts the reply short without pausing. */
    fun interrupt() {}
    /** The Agent needs the user, e.g. for an Approval. */
    fun attention() {}
    fun speaker(on: Boolean)
    /** The app went out of view, e.g. for the photo picker: frees the microphone but stays in voice chat for [foreground]. */
    fun background()
    /** Back in view: resumes what [background] paused. */
    fun foreground()
}

/** Resolves Server parts at each start; the Device owns capture, playback and unset system speech parts. */
class VoiceViewModel(device: SpeechEngine, session: SessionViewModel, server: ConnectedServer? = null, calls: LiveCalls? = null) : ViewModel() {
    private val engine = if (server != null) ServerSpeech(device, server) else device
    private val audio = (device as? LiveAudio)?.takeIf { server != null && it.callPeerSupported }
    val chat: VoiceChat = PickedVoiceChat(
        SpeechVoiceChat(engine, session, viewModelScope),
        audio?.let { audio ->
            joined(session, server, calls, { agent, id -> LiveCallVoiceChat(requireNotNull(server), audio) { agent to id } }) {
                LiveCallVoiceChat(requireNotNull(server), audio, session::liveSession)
            }
        },
        viewModelScope,
    ) { server?.call { it.call(VoiceOperations.Setup, Unit) } ?: VoiceSetup() }

    private fun joined(session: SessionViewModel, server: ConnectedServer?, calls: LiveCalls?, create: (AgentId, SessionId) -> VoiceChat, direct: () -> VoiceChat): VoiceChat {
        if (calls == null) return direct()
        val route = session.state.value.route
        return calls.attach(route.agentId, route.sessionId, viewModelScope, session::liveSession, name = { id ->
            catching { requireNotNull(server).call { it.call(AgentOperations.List, Unit) }.firstOrNull { it.id == id }?.name }.getOrNull() ?: id.value
        }, create)
    }

    init {
        viewModelScope.launch {
            session.state.map { it.voiceRequested }.distinctUntilChanged().filter { it }.collect { session.voiceStarted(); chat.start() }
        }
    }

    override fun onCleared() { if (!chat.state.value.live) chat.end() }
}

/** A Device-held [call] when the Server brokers them, else [speech]; decided at each start. */
class PickedVoiceChat(
    private val speech: VoiceChat,
    private val call: VoiceChat?,
    private val scope: CoroutineScope,
    private val offered: suspend () -> VoiceSetup,
) : VoiceChat {
    private var active = speech
    private var picking: Job? = null
    override val state: StateFlow<VoiceChatState>
        field = MutableStateFlow(VoiceChatState())

    init {
        scope.launch {
            val chats = listOfNotNull(speech, call)
            merge(*chats.map { chat -> chat.state.map { chat to it } }.toTypedArray()).collect { (chat, s) ->
                if (chat !== speech && s.live && active.state.value.phase == VoicePhase.Off) active = chat
                if (chat === active && picking?.isActive != true) state.value = s
            }
        }
    }

    override fun start() {
        if (state.value.phase != VoicePhase.Off) return
        if (call == null) return speech.also { active = it }.start()
        state.value = VoiceChatState(VoicePhase.Starting, speaker = state.value.speaker)
        picking = scope.launch {
            val setup = catching { offered() }.getOrDefault(VoiceSetup())
            active = if (setup.liveCalls) call else speech
            active.speaker(state.value.speaker)
            active.start()
            state.value = active.state.value
        }
    }

    override fun end() { picking?.cancel(); active.end(); state.value = active.state.value }
    override fun pause() = active.pause()
    override fun resume() = active.resume()
    override fun hold() = active.hold()
    override fun letGo() = active.letGo()
    override fun interrupt() = active.interrupt()
    override fun attention() = active.attention()
    override fun speaker(on: Boolean) { speech.speaker(on); call?.speaker(on) }
    override fun background() = active.background()
    override fun foreground() = active.foreground()
}

/**
 * Full duplex over a [Transcriber] and a [Synthesizer], the [device]'s unless given others: it keeps listening while
 * the reply streams and is spoken, and the user talking over it cuts it short and starts their next turn.
 */
class SpeechVoiceChat(
    private val device: SpeechEngine,
    private val session: SessionViewModel,
    private val scope: CoroutineScope,
    private val transcriber: Transcriber = device,
    private val synthesizer: Synthesizer = device,
) : VoiceChat {
    override val state: StateFlow<VoiceChatState>
        field = MutableStateFlow(VoiceChatState())
    private var ownsAudio = false
    private var reply: Job? = null
    /** Words of the reply spoken so far, to tell the user talking from the reply's echo. */
    private val said = mutableSetOf<String>()
    private var resumeInView = false
    private var speechGeneration = 0
    private var listenGeneration = 0

    override fun start() {
        session.stopReading()
        if (state.value.phase != VoicePhase.Off || !DeviceAudio.acquire(device, this)) return
        ownsAudio = true
        state.value = VoiceChatState(VoicePhase.Starting, speaker = state.value.speaker)
        val epoch = ++listenGeneration
        transcriber.authorize { error ->
            if (listenGeneration != epoch || state.value.phase != VoicePhase.Starting) return@authorize
            if (error != null) { end(); state.value = VoiceChatState(error = error) }
            else {
                state.update { it.copy(phase = VoicePhase.Listening) }
                hear()
            }
        }
    }

    override fun end() {
        resumeInView = false
        reply?.cancel()
        release()
        DeviceAudio.release(device, this)
        ownsAudio = false
        state.value = VoiceChatState(speaker = state.value.speaker)
    }

    override fun pause() {
        if (state.value.phase == VoicePhase.Off) return
        cutIn()
        release()
        state.update { it.copy(phase = VoicePhase.Listening, paused = true, heard = "", spoken = emptyMap()) }
    }

    override fun resume() {
        if (!state.value.paused) return
        state.update { it.copy(paused = false) }
        hear()
    }

    override fun hold() {
        if (state.value.phase in setOf(VoicePhase.Off, VoicePhase.Starting) || state.value.holding) return
        cutIn()
        state.update { it.copy(phase = VoicePhase.Listening, holding = true, heard = "", spoken = emptyMap()) }
        val epoch = ++listenGeneration
        transcriber.listen(
            untilPause = false,
            onPartial = { text -> if (listenGeneration == epoch && state.value.holding) state.update { it.copy(heard = text) } },
            onFinal = { text -> if (listenGeneration == epoch && state.value.holding) state.update { it.copy(heard = text) } },
            onError = { if (listenGeneration == epoch) fail(it) },
        )
    }

    override fun letGo() {
        if (!state.value.holding) return
        val text = state.value.heard
        val epoch = ++listenGeneration
        state.update { it.copy(holding = false, phase = VoicePhase.Thinking) }
        transcriber.finish(text, { result ->
            // Holding talks through a pause, so the turn is sent even while paused.
            if (listenGeneration == epoch && state.value.phase != VoicePhase.Off) {
                state.update { it.copy(phase = VoicePhase.Listening) }
                if (result.isBlank()) hear() else send(result)
            }
        }, { if (listenGeneration == epoch) fail(it) })
    }

    override fun background() {
        if (state.value.phase == VoicePhase.Off || state.value.paused) return
        resumeInView = true
        // Unlike pause, the run carries on: only the microphone and speech stop.
        reply?.cancel()
        release()
        state.update { it.copy(phase = VoicePhase.Listening, paused = true, holding = false, heard = "", spoken = emptyMap()) }
    }

    override fun foreground() {
        if (!resumeInView) return
        resumeInView = false
        resume()
    }

    override fun speaker(on: Boolean) {
        state.update { it.copy(speaker = on, spoken = if (on) it.spoken else emptyMap()) }
        if (!on && ownsAudio) synthesizer.stopSpeaking()
    }

    /**
     * Listens for the user's next turn. While the reply is spoken, words that aren't its echo cut it short; while it's
     * still thinking, only a whole sentence does, since silence and noise can be heard as a word or two.
     */
    private fun hear() {
        if (state.value.paused || state.value.phase == VoicePhase.Off) return
        val epoch = ++listenGeneration
        transcriber.listen(
            untilPause = true,
            onPartial = { text ->
                if (listenGeneration != epoch) return@listen
                when (state.value.phase) {
                    VoicePhase.Listening -> state.update { it.copy(heard = text) }
                    VoicePhase.Speaking -> if (isUser(text)) {
                        cutIn()
                        state.update { it.copy(phase = VoicePhase.Listening, heard = text, spoken = emptyMap()) }
                    }
                    else -> {}
                }
            },
            onFinal = { text ->
                if (listenGeneration != epoch) return@listen
                when (state.value.phase) {
                    VoicePhase.Listening -> if (text.isBlank()) hear() else send(text)
                    VoicePhase.Thinking -> if (isUser(text)) {
                        cutIn()
                        send(text)
                    } else hear()
                    VoicePhase.Speaking -> hear()
                    else -> {}
                }
            },
            onError = { if (listenGeneration == epoch) fail(it) },
        )
    }

    private fun fail(error: String) {
        if (state.value.phase != VoicePhase.Off) {
            end()
            state.update { it.copy(error = error) }
        }
    }

    private fun release() {
        if (!ownsAudio) return
        listenGeneration++
        speechGeneration++
        synthesizer.stopSpeaking()
        if (transcriber !== device) transcriber.stop()
        device.stop()
    }

    private fun isUser(text: String) = interrupts(text, said)

    private fun cutIn() {
        listenGeneration++
        speechGeneration++
        reply?.cancel()
        synthesizer.stopSpeaking()
        // A send still on its way starts its run once it lands, so stop after it.
        if (session.state.value.running) scope.launch {
            session.state.first { !it.sending }
            session.stop()
        }
    }

    private fun send(text: String) {
        state.update { it.copy(phase = VoicePhase.Thinking, heard = "") }
        said.clear()
        if (device.halfDuplex) { listenGeneration++; transcriber.stop() } else hear()
        reply = scope.launch {
            // A run that was just cut short may still be stopping.
            session.state.first { !it.running }
            val before = session.state.value.items.mapTo(mutableSetOf()) { it.id }
            session.send(text, voice = true)
            speakReply(before)
            state.update { if (it.phase == VoicePhase.Thinking || it.phase == VoicePhase.Speaking) it.copy(phase = VoicePhase.Listening, spoken = emptyMap()) else it }
            if (device.halfDuplex && !state.value.paused && state.value.phase == VoicePhase.Listening) hear()
        }
    }

    /** Speaks each finished sentence of the new replies while the run streams them, and returns once all is said. */
    private suspend fun speakReply(before: Set<String>) {
        val queued = mutableMapOf<String, Int>()
        val announced = mutableSetOf<String>()
        val pending = MutableStateFlow(0)
        // Spoken sentences in order, by message and where they end; the first is being read aloud.
        val playing = ArrayDeque<Pair<String?, Int>>()
        fun reach() {
            val (item, end) = playing.firstOrNull() ?: return
            if (item != null) state.update { s -> if (item in s.spoken) s.copy(spoken = s.spoken + (item to end)) else s }
        }
        fun say(text: String, item: String? = null, end: Int = 0) {
            if (!state.value.speaker) return
            if (text.length > 1000) {
                text.chunked(1000).forEach { say(it, item, end) }
                return
            }
            val words = speakable(text).ifBlank { return }
            said += words(words)
            pending.update { it + 1 }
            state.update { s -> s.copy(phase = VoicePhase.Speaking, spoken = if (item != null && item !in s.spoken) s.spoken + (item to 0) else s.spoken) }
            playing.addLast(item to end)
            if (playing.size == 1) reach()
            val epoch = speechGeneration
            synthesizer.speak(words, {
                if (speechGeneration == epoch) {
                    pending.update { it - 1 }
                    playing.removeFirstOrNull()
                    reach()
                }
            }, { if (speechGeneration == epoch) fail(it) })
        }
        // Sending finishes before the Server starts the run, so the reply is done only once the run has started and ended.
        var started = false
        session.state.first { s ->
            // The reply is what follows the message sent; older pages loading meanwhile come before it.
            val sent = s.items.indexOfLast { it is ChatItem.User && it.id !in before }
            val fresh = if (sent < 0) emptyList() else s.items.drop(sent + 1).filter { it.id !in before }
            val errors = s.items.filter { it is ChatItem.Error && it.id !in before }
            started = started || s.data?.live?.running == true || errors.isNotEmpty() || fresh.any { it is ChatItem.Assistant || it is ChatItem.ToolCall }
            val done = started && !s.running
            for (item in fresh + errors) when (item) {
                // A sentence at a time, so the next is ready to play before the one before it ends, however much arrived at once.
                is ChatItem.Assistant -> for (end in sentenceEnds(item.text, queued[item.id] ?: 0) + if (done) listOf(item.text.length) else emptyList()) {
                    val from = queued[item.id] ?: 0
                    if (end > from) {
                        queued[item.id] = end
                        say(item.text.substring(from, end), item.id, end)
                    }
                }
                is ChatItem.ToolCall -> if (item.waiting && announced.add(item.id)) say("I need your answer on screen.")
                is ChatItem.Error -> if (announced.add(item.id)) say("Something went wrong.")
                else -> {}
            }
            done
        }
        pending.first { it <= 0 }
    }
}

/**
 * Whether [heard] is the user talking rather than the echo of the reply's [said] words: most of what was heard last isn't
 * the reply. Only the latest words count, so echo misheard over a long reply doesn't add up to an interruption.
 */
internal fun interrupts(heard: String, said: Set<String>): Boolean {
    val recent = words(heard).takeLast(8)
    val new = recent.count { it !in said }
    return new >= 3 && new * 2 > recent.size
}

/** The ends of the complete sentences in [text] after [from]. */
internal fun sentenceEnds(text: String, from: Int) = (from until text.length - 1)
    .filter { text[it] == '\n' || (text[it] in ".!?:;" && text[it + 1].isWhitespace()) }.map { it + 1 }

/** [markdown] as it should be read aloud. */
fun speakable(markdown: String) = markdown
    .replace(Regex("(?s)```.*?```|~~~.*?~~~"), " code block ")
    .replace(Regex("!\\[[^\\]]*]\\([^)]*\\)"), "")
    .replace(Regex("""!?\[([^\]]*)]\([^)]*\)"""), "$1")
    .replace(Regex("""^\s*(?:[-+]|\d+\.)\s+""", RegexOption.MULTILINE), "")
    .replace(Regex("""[*_`#>|~]"""), "")
    .trim()

internal fun words(text: String) = text.lowercase().filter { it.isLetterOrDigit() || it.isWhitespace() }.split(Regex("""\s+""")).filter { it.isNotEmpty() }
