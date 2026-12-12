package kinuvo.server.rpc

import kinuvo.protocol.voice.VoiceOperations

internal fun RouteBuilder.voiceRoutes() = with(VoiceOperations) {
    bind(CallStart, ordered = true) { caller.startLiveCall(it) }
    bind(CallPeer, ordered = true) { caller.liveCallPeer(it) }
    bind(CallPause, ordered = true) { caller.pauseLiveCall(it.callId) }
    bind(CallResume, ordered = true) { caller.resumeLiveCall(it.callId) }
    bind(CallEnd, ordered = true) { caller.endLiveCall(it.callId) }
    bind(LiveSettings) { server.voice.liveSettings() }
    bind(SaveLive) { server.voice.saveLive(it) }
    bind(Models) { server.voice.models() }
    bind(Setup) { server.voice.setup() }
    bind(Download) { server.voice.download(it) }
    bind(CancelDownload) { server.voice.cancelDownload() }
    bind(Remove) { server.voice.remove(it) }
    bind(Select) { server.voice.select(it) }
    bind(Language) { server.voice.language(it) }
    bind(Transcribe) { server.voice.transcribe(it) }
    bind(Synthesize) { server.voice.synthesize(it) }
}
