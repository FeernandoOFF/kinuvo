package kinuvo.protocol.voice

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.serializer

sealed class VoiceError(override val code: String, override val message: String) : OperationError {
    data object NoDownloads : VoiceError(WireErrorCode.Unavailable, "Downloaded voice models are unavailable on this Server")
    data object NoTranscription : VoiceError(WireErrorCode.Unavailable, "Server transcription is not configured")
    data object NoSynthesis : VoiceError(WireErrorCode.Unavailable, "Server synthesis is not configured")
    data object NoLiveVoice : VoiceError(WireErrorCode.Unavailable, "Live voice is unavailable or disabled on this Server")
    data object RequestActive : VoiceError(WireErrorCode.Conflict, "Voice request is already active")
    data object CallActive : VoiceError(WireErrorCode.Conflict, "A live voice call is already active on this connection")
    data class NoAgent(val id: AgentId) : VoiceError(WireErrorCode.NotFound, "No agent '$id'")
    data class NoModel(val id: String) : VoiceError(WireErrorCode.NotFound, "No voice model '$id'")
    /** The provider refused or couldn't start a call; [reason] is worded for the user. */
    data class CallFailed(val reason: String) : VoiceError(WireErrorCode.Unavailable, reason)
    /** The model state doesn't allow the request, such as a download already running; [reason] is worded for the user. */
    data class Conflict(val reason: String) : VoiceError(WireErrorCode.Conflict, reason)
    /** A recording, call offer, language or model choice that can't be used; [reason] is worded for the user. */
    data class Invalid(val reason: String) : VoiceError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<VoiceError>(VoiceError::class, "voice", WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.Unavailable, WireErrorCode.InvalidParams)
}

object VoiceOperations : OperationFamily<VoiceError>(VoiceError, since = 9) {
    val Models = query("voice.models", Unit.serializer(), VoiceModelsState.serializer(), Management)
    /** Starts a download, and a resend while it runs is a conflict. */
    val Download = command("voice.download", String.serializer(), Unit.serializer(), Retry.Never, Management)
    val CancelDownload = command("voice.cancelDownload", Unit.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    val Remove = command("voice.remove", String.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    val Select = command("voice.select", VoiceSelection.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    val Language = command("voice.language", String.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    val Setup = query("voice.setup", Unit.serializer(), VoiceSetup.serializer(), Device)
    /** Changes nothing on the Server, so a resend only repeats the work. */
    val Transcribe = command("voice.transcribe", TranscribeParams.serializer(), String.serializer(), Retry.Idempotent, Device)
    val Synthesize = command("voice.synthesize", SynthesizeParams.serializer(), SpeechAudio.serializer(), Retry.Idempotent, Device)
    /** Stops a Transcribe or Synthesize of this connection; a resend finds nothing to stop. */
    val Cancel = command("voice.cancel", CancelVoiceParams.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    val LiveSettings = query("voice.live.settings", Unit.serializer(), LiveVoiceSettings.serializer(), Device)
    val SaveLive = command("voice.live.save", Boolean.serializer(), LiveVoiceSettings.serializer(), Retry.Idempotent, Management)
    /** Starts a live call the Device holds; the Server answers its WebRTC offer and then sends [CallUpdate]s. A resend starts a second call, which is refused while the first lives. */
    val CallStart = command("voice.call.start", LiveCallParams.serializer(), LiveCallAnswer.serializer(), Retry.Never, Device)
    val CallPeer = command("voice.call.peer", LivePeerParams.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    val CallPause = command("voice.call.pause", LiveCallRef.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    val CallResume = command("voice.call.resume", LiveCallRef.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    val CallEnd = command("voice.call.end", LiveCallRef.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    val CallUpdate = event("voice.call.update", LiveCallUpdate.serializer(), Device)
}
