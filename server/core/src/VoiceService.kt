package kinuvo.server

import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.server.plugin.Audio
import kinuvo.server.plugin.AudioFormat
import kinuvo.server.voice.MAX_RECORDING_BYTES
import kinuvo.server.plugin.ServerVoice
import kinuvo.server.plugin.VoiceProviders
import kotlinx.coroutines.CancellationException
import kinuvo.protocol.voice.*
import kotlin.io.encoding.Base64

/** Speech through the models the Server downloaded and runs itself, else its configured OpenAI-compatible providers. */
class VoiceService internal constructor(private val harness: AgentRuntime, private val changed: () -> Unit) {
    private val downloaded get() = harness.serverVoice
    context(_: Raise<VoiceError>)
    private fun local() = downloaded ?: raise(VoiceError.NoDownloads)

    /** A selected downloaded model takes precedence over configured OpenAI-compatible providers. */
    val providers get() = downloaded?.providers.let { local ->
        VoiceProviders(local?.transcriber ?: harness.voice.transcriber, harness.voice.processor, local?.synthesizer ?: harness.voice.synthesizer,
            harness.voice.liveCalls.takeIf { harness.liveVoiceEnabled })
    }

    suspend fun liveSettings(): LiveVoiceSettings {
        val provider = harness.voice.liveCalls
        val fix = provider?.unavailable()
        return LiveVoiceSettings(provider != null && fix == null, harness.liveVoiceEnabled, fix?.let { LiveUnavailable(it.reason, it.signInProvider) })
    }

    suspend fun saveLive(enabled: Boolean): LiveVoiceSettings {
        harness.liveVoiceEnabled = enabled
        changed()
        return liveSettings()
    }

    suspend fun models(): VoiceModelsState = downloaded?.state() ?: VoiceModelsState()

    /** Live calls count only while their provider can start one, e.g. while the owner is signed in. */
    suspend fun setup() = providers.setup.let { if (it.liveCalls && providers.liveCalls?.available() != true) it.copy(liveCalls = false) else it }

    /** The local models' own refusals, worded for the user: a bad argument is invalid, a state that doesn't allow it a conflict. */
    context(_: Raise<VoiceError>)
    private inline fun <T> refusing(block: () -> T): T = try { block() }
    catch (e: CancellationException) { throw e }
    catch (e: IllegalArgumentException) { raise(VoiceError.Invalid(e.message ?: "Invalid voice request")) }
    catch (e: IllegalStateException) { raise(VoiceError.Conflict(e.message ?: "Voice models can't do that now")) }

    /** A speech provider rejects bad audio or text with an IllegalArgumentException. */
    context(_: Raise<VoiceError>)
    private inline fun <T> invalidInput(block: () -> T): T =
        try { block() } catch (e: IllegalArgumentException) { raise(VoiceError.Invalid(e.message ?: "Invalid voice request")) }

    context(_: Raise<VoiceError>)
    private fun known(id: String): ServerVoice = local().also { if (it.state().models.none { model -> model.id == id }) raise(VoiceError.NoModel(id)) }

    context(_: Raise<VoiceError>)
    suspend fun download(id: String) { val voice = known(id); refusing { voice.download(id) } }

    context(_: Raise<VoiceError>)
    fun cancelDownload() = local().cancelDownload()

    context(_: Raise<VoiceError>)
    suspend fun remove(id: String) { val voice = known(id); refusing { voice.remove(id) }; changed() }

    context(_: Raise<VoiceError>)
    suspend fun select(selection: VoiceSelection) { val voice = local(); refusing { voice.select(selection) }; changed() }

    context(_: Raise<VoiceError>)
    fun language(language: String) { val voice = local(); refusing { voice.language(language) } }

    context(_: Raise<VoiceError>)
    suspend fun transcribe(p: TranscribeParams): String {
        val provider = providers.transcriber ?: raise(VoiceError.NoTranscription)
        if (p.base64.length > (MAX_RECORDING_BYTES + 2) / 3 * 4) raise(VoiceError.Invalid("Recording is too large"))
        val bytes = try { Base64.decode(p.base64) } catch (_: IllegalArgumentException) { raise(VoiceError.Invalid("Recording isn't valid audio")) }
        return invalidInput { provider.transcribe(Audio(bytes, AudioFormat.Wav)) }
    }

    context(_: Raise<VoiceError>)
    suspend fun synthesize(p: SynthesizeParams): SpeechAudio {
        val provider = providers.synthesizer ?: raise(VoiceError.NoSynthesis)
        return SpeechAudio(Base64.encode(invalidInput { provider.synthesize(p.text) }.bytes))
    }
}
